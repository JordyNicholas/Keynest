package dev.keynest.manager.auth.csrf;

import static org.assertj.core.api.Assertions.assertThat;

import dev.keynest.manager.auth.SessionTokenDigest;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** Same bounded-state, replica and owner-transaction contract on H2 and real PostgreSQL. */
@org.junit.jupiter.api.extension.ExtendWith(OutputCaptureExtension.class)
abstract class BrowserCsrfStateContract {
  @Autowired
  DataSource source;
  @Autowired
  PlatformTransactionManager manager;
  @Autowired
  JdbcTemplate jdbc;
  MutableClock clock;
  BrowserCsrfState state;

  @BeforeEach
  void resetOnlyThisIsolatedDatabase() {
    for (String table : new String[]{"browser_csrf_sessions", "browser_csrf_bootstraps", "browser_csrf_admissions",
      "browser_csrf_clients", "verification_delivery_jobs", "verification_challenges", "expiry_notification_outbox",
      "vault_items", "auth_sessions", "users"})
      jdbc.update("DELETE FROM " + table);
    clock = new MutableClock();
    state = replica(new BrowserCsrfState.Limits(4, 3, 4, 8, 2, 3, 200));
  }

  @Test
  void loadsDoNotAllocateOrRefreshAnythingAndValuesAreClearedRedactedAndUseTimeExpired() {
    assertThat(state.loadBootstrap(digest()).isEmpty()).isTrue();
    assertThat(state.loadSession(digest()).isEmpty()).isTrue();
    assertThat(total()).isZero();
    String id = digest(), expected = nonce();
    char[] input = expected.toCharArray();
    assertThat(state.admitBootstrap(id, input, "client-a")).isEqualTo(BrowserCsrfState.Admission.ACCEPTED);
    assertThat(zero(input)).isTrue();
    int before = total();
    try (var loaded = state.loadBootstrap(id).orElseThrow()) {
      AtomicReference<char[]> exposed = new AtomicReference<>();
      boolean equal = loaded.useValue(value -> {
        exposed.set(value);
        return expected.equals(new String(value));
      });
      assertThat(equal).isTrue();
      assertThat(zero(exposed.get())).isTrue();
      assertThat(loaded.toString().equals("StoredCsrfValue[redacted]")).isTrue();
      clock.advance(299);
      assertThat(matches(state.loadBootstrap(id), expected)).isTrue();
      assertThat(total()).isEqualTo(before);
      clock.advance(1);
      assertThat(state.loadBootstrap(id).isEmpty()).isTrue();
      assertThat(unavailable(() -> loaded.useValue(value -> true))).isTrue();
    }
    assertThat(total()).isEqualTo(before);
  }

  @Test
  void duplicateAdmissionDoesNotReplaceTheValueExtendExpiryOrRecordAnotherEvent() {
    String id = digest(), expected = nonce();
    admit(id, expected, "client-a");
    clock.advance(60);
    char[] another = nonce().toCharArray();
    assertThat(state.admitBootstrap(id, another, "client-other")).isEqualTo(BrowserCsrfState.Admission.EXISTS);
    assertThat(zero(another)).isTrue();
    assertThat(matches(state.loadBootstrap(id), expected)).isTrue();
    assertThat(rows("browser_csrf_admissions")).isEqualTo(1);
    assertThat(rows("browser_csrf_clients")).isEqualTo(1);
    clock.advance(240);
    assertThat(state.loadBootstrap(id).isEmpty()).isTrue();
  }

  @Test
  void perClientAndGlobalMinuteLimitsAreSharedAndDenialsDoNotGrowClientOrEventState() {
    state = replica(new BrowserCsrfState.Limits(4, 3, 4, 8, 1, 2, 200));
    admit(digest(), nonce(), "client-a");
    var otherReplica = replica(new BrowserCsrfState.Limits(4, 3, 4, 8, 1, 2, 200));
    assertThat(otherReplica.admitBootstrap(digest(), nonce().toCharArray(), "client-a"))
      .isEqualTo(BrowserCsrfState.Admission.CLIENT_LIMIT);
    admit(digest(), nonce(), "client-b");
    assertThat(otherReplica.admitBootstrap(digest(), nonce().toCharArray(), "client-c"))
      .isEqualTo(BrowserCsrfState.Admission.GLOBAL_LIMIT);
    assertThat(rows("browser_csrf_clients")).isEqualTo(2);
    assertThat(rows("browser_csrf_admissions")).isEqualTo(2);
    clock.advance(60);
    admit(digest(), nonce(), "client-c");
    assertThat(rows("browser_csrf_clients")).isEqualTo(3);
  }

  @Test
  void eventAndClientCapacitiesRefuseWithoutEvictingActiveKeys() {
    state = replica(new BrowserCsrfState.Limits(4, 3, 1, 2, 2, 3, 200));
    admit(digest(), nonce(), "client-a");
    assertThat(state.admitBootstrap(digest(), nonce().toCharArray(), "client-b"))
      .isEqualTo(BrowserCsrfState.Admission.CLIENT_CAPACITY);
    clock.advance(61);
    admit(digest(), nonce(), "client-a");
    clock.advance(61);
    assertThat(state.admitBootstrap(digest(), nonce().toCharArray(), "client-a"))
      .isEqualTo(BrowserCsrfState.Admission.EVENT_CAPACITY);
    assertThat(rows("browser_csrf_clients")).isEqualTo(1);
    assertThat(rows("browser_csrf_admissions")).isEqualTo(2);
    clock.advance(3601);
    assertThat(state.cleanBatch()).isEqualTo(5);
    admit(digest(), nonce(), "client-b");
  }

  @Test
  void replicasCannotOversubscribeTheLastBootstrapSlot() throws Exception {
    var limits = new BrowserCsrfState.Limits(1, 3, 4, 8, 2, 3, 200);
    var first = replica(limits);
    var second = replica(limits);
    var start = new CountDownLatch(1);
    char[] a = nonce().toCharArray(), b = nonce().toCharArray();
    try (var executor = Executors.newFixedThreadPool(2)) {
      var x = executor.submit(() -> {
        await(start);
        return first.admitBootstrap(digest(), a, "client-a");
      });
      var y = executor.submit(() -> {
        await(start);
        return second.admitBootstrap(digest(), b, "client-b");
      });
      start.countDown();
      assertThat(java.util.List.of(x.get(10, TimeUnit.SECONDS), y.get(10, TimeUnit.SECONDS)))
        .containsExactlyInAnyOrder(BrowserCsrfState.Admission.ACCEPTED, BrowserCsrfState.Admission.BOOTSTRAP_CAPACITY);
    }
    assertThat(zero(a) && zero(b)).isTrue();
    assertThat(rows("browser_csrf_bootstraps")).isEqualTo(1);
    assertThat(rows("browser_csrf_admissions")).isEqualTo(1);
    assertThat(rows("browser_csrf_clients")).isEqualTo(1);
  }

  @Test
  void concurrentReplicasCannotOversubscribeClientOrGlobalAdmissionLimits() throws Exception {
    for (boolean sameClient : new boolean[]{true, false}) {
      resetOnlyThisIsolatedDatabase();
      var limits = new BrowserCsrfState.Limits(4, 3, 4, 8, sameClient ? 1 : 2, sameClient ? 3 : 1, 200);
      var first = replica(limits);
      var second = replica(limits);
      var start = new CountDownLatch(1);
      try (var executor = Executors.newFixedThreadPool(2)) {
        var a = executor.submit(() -> {
          await(start);
          return first.admitBootstrap(digest(), nonce().toCharArray(), "client-a");
        });
        var b = executor.submit(() -> {
          await(start);
          return second.admitBootstrap(digest(), nonce().toCharArray(), sameClient ? "client-a" : "client-b");
        });
        start.countDown();
        assertThat(java.util.List.of(a.get(10, TimeUnit.SECONDS), b.get(10, TimeUnit.SECONDS)))
          .containsExactlyInAnyOrder(BrowserCsrfState.Admission.ACCEPTED,
            sameClient ? BrowserCsrfState.Admission.CLIENT_LIMIT : BrowserCsrfState.Admission.GLOBAL_LIMIT);
      }
      assertThat(rows("browser_csrf_bootstraps")).isEqualTo(1);
      assertThat(rows("browser_csrf_clients")).isEqualTo(1);
      assertThat(rows("browser_csrf_admissions")).isEqualTo(1);
    }
  }

  @Test
  void concurrentOwnersCannotOversubscribeTheLastAuthenticatedBindingSlot() throws Exception {
    state = replica(new BrowserCsrfState.Limits(4, 1, 4, 8, 2, 3, 200));
    UUID first = owner(), second = owner();
    String a = session(first, true, clock.instant().plusSeconds(600));
    String b = session(second, true, clock.instant().plusSeconds(600));
    String aValue = nonce(), bValue = nonce();
    var start = new CountDownLatch(1);
    try (var executor = Executors.newFixedThreadPool(2)) {
      var x = executor.submit(() -> {
        await(start);
        return unavailable(() -> bind(first, a, aValue));
      });
      var y = executor.submit(() -> {
        await(start);
        return unavailable(() -> bind(second, b, bValue));
      });
      start.countDown();
      assertThat(java.util.List.of(x.get(10, TimeUnit.SECONDS), y.get(10, TimeUnit.SECONDS)))
        .containsExactlyInAnyOrder(false, true);
    }
    assertThat(rows("browser_csrf_sessions")).isEqualTo(1);
    assertThat(matches(state.loadSession(a), aValue) ^ matches(state.loadSession(b), bValue)).isTrue();
  }

  @Test
  void explicitBootstrapRemovalPreservesAcceptedAdmissionQuotasAndAccountSessions() {
    UUID owner = owner();
    String parent = session(owner, true, clock.instant().plusSeconds(600));
    String value = nonce();
    bind(owner, parent, value);
    String bootstrap = digest();
    admit(bootstrap, nonce(), "client-a");
    state.removeBootstrap(bootstrap);
    state.removeBootstrap(bootstrap);
    assertThat(state.loadBootstrap(bootstrap).isEmpty()).isTrue();
    assertThat(matches(state.loadSession(parent), value)).isTrue();
    assertThat(rows("browser_csrf_admissions")).isEqualTo(1);
    assertThat(rows("browser_csrf_clients")).isEqualTo(1);
    assertThat(rows("auth_sessions")).isEqualTo(1);
    assertThat(rows("users")).isEqualTo(1);
  }

  @Test
  void bootstrapConsumptionIsOwnerOrderedSingleUseAndRollsBackWithIssuance() {
    UUID owner = owner();
    String id = digest(), expected = nonce();
    admit(id, expected, "client-a");
    assertThat(illegal(() -> state.consumeBootstrap(owner, id))).isTrue();
    boolean consumed = new TransactionTemplate(manager).execute(status -> {
      boolean result = state.consumeBootstrap(owner, id);
      status.setRollbackOnly();
      return result;
    });
    assertThat(consumed).isTrue();
    assertThat(matches(state.loadBootstrap(id), expected)).isTrue();
    assertThat(
      new TransactionTemplate(manager).<Boolean>execute(status -> state.consumeBootstrap(UUID.randomUUID(), id)))
      .isFalse();
    assertThat(new TransactionTemplate(manager).<Boolean>execute(status -> state.consumeBootstrap(owner, id))).isTrue();
    assertThat(new TransactionTemplate(manager).<Boolean>execute(status -> state.consumeBootstrap(owner, id)))
      .isFalse();
    assertThat(state.loadBootstrap(id).isEmpty()).isTrue();
  }

  @Test
  void aSecondFactorPasswordStepKeepsTheBootstrapForTheWholeChallengeAndNeverShortensIt() {
    UUID owner = owner();
    String id = digest(), expected = nonce();
    admit(id, expected, "client-a");
    clock.advance(240);
    var until = clock.instant().plusSeconds(300);
    assertThat(illegal(() -> state.extendBootstrap(owner, id, until))).isTrue();
    assertThat(illegal(() -> new TransactionTemplate(manager)
      .execute(status -> state.extendBootstrap(owner, id, clock.instant().plusSeconds(301))))).isTrue();
    assertThat(illegal(
      () -> new TransactionTemplate(manager).execute(status -> state.extendBootstrap(owner, id, clock.instant()))))
      .isTrue();
    assertThat(new TransactionTemplate(manager).<Boolean>execute(status -> state.extendBootstrap(owner, id, until)))
      .isTrue();
    // A shorter extension keeps the longer expiry.
    assertThat(new TransactionTemplate(manager)
      .<Boolean>execute(status -> state.extendBootstrap(owner, id, clock.instant().plusSeconds(10)))).isTrue();
    clock.advance(120);
    assertThat(matches(state.loadBootstrap(id), expected)).isTrue();
    clock.advance(181);
    assertThat(state.loadBootstrap(id).isEmpty()).isTrue();
    assertThat(new TransactionTemplate(manager)
      .<Boolean>execute(status -> state.extendBootstrap(owner, id, clock.instant().plusSeconds(60)))).isFalse();
    assertThat(new TransactionTemplate(manager)
      .<Boolean>execute(status -> state.extendBootstrap(owner, digest(), clock.instant().plusSeconds(60)))).isFalse();
  }

  @Test
  void competingOwnerTransactionsCannotConsumeOneBootstrapTwice() throws Exception {
    UUID owner = owner();
    String id = digest();
    admit(id, nonce(), "client-a");
    var start = new CountDownLatch(1);
    try (var executor = Executors.newFixedThreadPool(2)) {
      var a = executor.submit(() -> {
        await(start);
        return new TransactionTemplate(manager).execute(s -> state.consumeBootstrap(owner, id));
      });
      var b = executor.submit(() -> {
        await(start);
        return new TransactionTemplate(manager).execute(s -> state.consumeBootstrap(owner, id));
      });
      start.countDown();
      assertThat(java.util.List.of(a.get(10, TimeUnit.SECONDS), b.get(10, TimeUnit.SECONDS)))
        .containsExactlyInAnyOrder(true, false);
    }
  }

  @Test
  void expiryIsRefreshedAfterAnOwnerLockWaitRatherThanBeforeIt() throws Exception {
    UUID owner = owner();
    var prepared = new CountDownLatch(1);
    AtomicReference<Thread> worker = new AtomicReference<>();
    // This isolated JDBC-only transaction manager and its template share the same wrapped datasource.
    // The probe signals before the worker's owner SELECT blocks; it never inspects parameters or rows.
    var wrapped = new org.springframework.jdbc.datasource.DelegatingDataSource(source) {
      @Override
      public java.sql.Connection getConnection() throws java.sql.SQLException {
        var connection = super.getConnection();
        return (java.sql.Connection) java.lang.reflect.Proxy.newProxyInstance(
          java.sql.Connection.class.getClassLoader(), new Class<?>[]{java.sql.Connection.class},
          (proxy, method, args) -> {
            if (Thread.currentThread() == worker.get() && method.getName().equals("prepareStatement") && args != null
              && args.length > 0 && args[0] instanceof String query && query.startsWith("SELECT id FROM users"))
              prepared.countDown();
            try {
              return method.invoke(connection, args);
            } catch (java.lang.reflect.InvocationTargetException failure) {
              throw failure.getCause();
            }
          });
      }
    };
    var localManager = new org.springframework.jdbc.datasource.DataSourceTransactionManager(wrapped);
    var localJdbc = new JdbcTemplate(wrapped);
    var waiting = new BrowserCsrfState(wrapped, localManager, clock);
    String id = digest();
    assertThat(waiting.admitBootstrap(id, nonce().toCharArray(), "client-a"))
      .isEqualTo(BrowserCsrfState.Admission.ACCEPTED);
    try (var executor = Executors.newSingleThreadExecutor()) {
      AtomicReference<java.util.concurrent.Future<Boolean>> result = new AtomicReference<>();
      new TransactionTemplate(localManager).executeWithoutResult(status -> {
        localJdbc.queryForList("SELECT id FROM users WHERE id = ? FOR UPDATE", UUID.class, owner);
        result.set(executor.submit(() -> {
          worker.set(Thread.currentThread());
          return new TransactionTemplate(localManager).execute(next -> waiting.consumeBootstrap(owner, id));
        }));
        await(prepared);
        clock.advance(300);
      });
      assertThat(result.get().get(10, TimeUnit.SECONDS)).isFalse();
    }
    assertThat(waiting.loadBootstrap(id).isEmpty()).isTrue();
    assertThat(rows("browser_csrf_bootstraps")).isEqualTo(1);
  }

  @Test
  void sessionValuesRequireLiveCorrectOwnerCookieNamespaceAndDoNotRotateOnLoadOrConflict() {
    UUID owner = owner(), other = owner();
    String bearer = session(owner, false, clock.instant().plusSeconds(600));
    String expired = session(owner, true, clock.instant());
    String cookie = session(owner, true, clock.instant().plusSeconds(600));
    for (String denied : java.util.List.of(bearer, expired))
      assertThat(unavailable(() -> bind(owner, denied, nonce()))).isTrue();
    assertThat(unavailable(() -> bind(other, cookie, nonce()))).isTrue();
    String expected = nonce();
    bind(owner, cookie, expected);
    assertThat(matches(state.loadSession(cookie), expected)).isTrue();
    assertThat(unavailable(() -> bind(owner, cookie, nonce()))).isTrue();
    assertThat(matches(state.loadSession(cookie), expected)).isTrue();
    clock.advance(600);
    assertThat(state.loadSession(cookie).isEmpty()).isTrue();
    assertThat(rows("browser_csrf_sessions")).isEqualTo(1);
  }

  @Test
  void capacityFailureAbortsTheParentIssuanceAndLoweredCapsPreserveExistingBindings() {
    UUID owner = owner();
    String first = session(owner, true, clock.instant().plusSeconds(600)), expected = nonce();
    bind(owner, first, expected);
    String second = session(owner, true, clock.instant().plusSeconds(600)), otherValue = nonce();
    bind(owner, second, otherValue);
    state = replica(new BrowserCsrfState.Limits(4, 1, 4, 8, 2, 3, 200));
    assertThat(matches(state.loadSession(second), otherValue)).isTrue();
    String failed = digest(), bootstrap = digest(), bootstrapValue = nonce();
    admit(bootstrap, bootstrapValue, "client-a");
    char[] input = nonce().toCharArray();
    assertThat(unavailable(() -> new TransactionTemplate(manager).execute(status -> {
      jdbc.queryForList("SELECT id FROM users WHERE id = ? FOR UPDATE", UUID.class, owner);
      assertThat(state.consumeBootstrap(owner, bootstrap)).isTrue();
      insertSession(owner, failed, true, clock.instant().plusSeconds(600));
      state.bindSession(owner, failed, input);
      return true;
    }))).isTrue();
    assertThat(zero(input)).isTrue();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM auth_sessions WHERE token_digest = ?", Integer.class, failed))
      .isZero();
    assertThat(matches(state.loadSession(first), expected)).isTrue();
    assertThat(matches(state.loadBootstrap(bootstrap), bootstrapValue)).isTrue();
    assertThat(rows("browser_csrf_sessions")).isEqualTo(2);
  }

  @Test
  void parentRevocationOrTransportAndExpiryChangesRefuseExistingBindings() {
    UUID owner = owner();
    String cookie = session(owner, true, clock.instant().plusSeconds(600));
    bind(owner, cookie, nonce());
    jdbc.update("UPDATE auth_sessions SET transport_kind = 'BEARER' WHERE token_digest = ?", cookie);
    assertThat(state.loadSession(cookie).isEmpty()).isTrue();
    jdbc.update("UPDATE auth_sessions SET transport_kind = 'BROWSER_COOKIE', expires_at = ? WHERE token_digest = ?",
      clock.instant().atOffset(ZoneOffset.UTC), cookie);
    assertThat(state.loadSession(cookie).isEmpty()).isTrue();
    jdbc.update("DELETE FROM auth_sessions WHERE user_id = ?", owner);
    assertThat(rows("browser_csrf_sessions")).isZero();
  }

  /** A request that began just before the expiry may still be extending the session, so cleanup waits a minute. */
  @Test
  void cleanupKeepsABindingForAMinuteAfterItsExpiryButItIsRefusedAtOnce() {
    UUID owner = owner();
    String cookie = session(owner, true, clock.instant().plusSeconds(600));
    bind(owner, cookie, nonce());
    clock.advance(601);
    assertThat(state.loadSession(cookie).isEmpty()).isTrue();
    assertThat(state.cleanBatch()).isZero();
    clock.advance(60);
    assertThat(state.cleanBatch()).isEqualTo(1);
    assertThat(rows("browser_csrf_sessions")).isZero();
  }

  @Test
  void oneBatchBudgetCoversEveryStateTableAndNeverEvictsLiveRows() {
    state = replica(new BrowserCsrfState.Limits(4, 3, 4, 8, 2, 3, 2));
    for (int i = 0; i < 3; i++)
      admit(digest(), nonce(), "client-" + i);
    UUID owner = owner();
    bind(owner, session(owner, true, clock.instant().plusSeconds(600)), nonce());
    clock.advance(3601);
    int removed = 0;
    for (int i = 0; i < 7; i++) {
      int batch = state.cleanBatch();
      assertThat(batch).isBetween(0, 2);
      removed += batch;
    }
    assertThat(removed).isEqualTo(10);
    assertThat(total()).isZero();
    admit(digest(), nonce(), "client-live");
    bind(owner, session(owner, true, clock.instant().plusSeconds(600)), nonce());
    assertThat(state.cleanBatch()).isZero();
    assertThat(rows("browser_csrf_sessions")).isEqualTo(1);
    assertThat(rows("browser_csrf_bootstraps")).isEqualTo(1);
  }

  @Test
  void failuresAreAtomicFixedAndDoNotLeakExpectedValues(CapturedOutput output) {
    String expected = nonce();
    char[] input = expected.toCharArray();
    jdbc.execute("ALTER TABLE browser_csrf_admissions ADD CONSTRAINT synthetic_csrf_failure CHECK (1 = 0)");
    try {
      assertThat(unavailable(() -> state.admitBootstrap(digest(), input, "client-a"))).isTrue();
      assertThat(zero(input)).isTrue();
      assertThat(total()).isZero();
      assertThat(!output.getAll().contains(expected)).isTrue();
    } finally {
      jdbc.execute("ALTER TABLE browser_csrf_admissions DROP CONSTRAINT synthetic_csrf_failure");
    }
    String id = digest();
    admit(id, expected, "client-a");
    try (var value = state.loadBootstrap(id).orElseThrow()) {
      AtomicReference<char[]> exposed = new AtomicReference<>();
      assertThat(unavailable(() -> value.useValue(copy -> {
        exposed.set(copy);
        throw new IllegalStateException(new String(copy));
      }))).isTrue();
      assertThat(zero(exposed.get())).isTrue();
      value.close();
      assertThat(unavailable(() -> value.useValue(copy -> true))).isTrue();
    }
  }

  @Test
  void contextIsolationAndInvalidInputsRefuseBeforeAllocationAndClearArrays() {
    for (char[] input : new char[][]{new char[0], new char[513], "bad\nvalue".toCharArray()}) {
      assertThat(illegal(() -> state.admitBootstrap(digest(), input, "client-a"))).isTrue();
      assertThat(zero(input)).isTrue();
    }
    char[] input = nonce().toCharArray();
    assertThat(illegal(() -> state.admitBootstrap("not-a-digest", input, "client-a"))).isTrue();
    assertThat(zero(input)).isTrue();
    char[] nested = nonce().toCharArray();
    assertThat(illegal(
      () -> new TransactionTemplate(manager).execute(status -> state.admitBootstrap(digest(), nested, "client-a"))))
      .isTrue();
    assertThat(zero(nested)).isTrue();
    var readonly = new TransactionTemplate(manager);
    readonly.setReadOnly(true);
    char[] token = nonce().toCharArray();
    assertThat(illegal(() -> readonly.execute(status -> {
      state.bindSession(UUID.randomUUID(), digest(), token);
      return true;
    }))).isTrue();
    assertThat(zero(token)).isTrue();
    var serializable = new TransactionTemplate(manager);
    serializable.setIsolationLevel(TransactionDefinition.ISOLATION_SERIALIZABLE);
    UUID owner = owner();
    assertThat(unavailable(() -> serializable.execute(status -> state.consumeBootstrap(owner, digest())))).isTrue();
    assertThat(total()).isZero();
  }

  private BrowserCsrfState replica(BrowserCsrfState.Limits limits) {
    return new BrowserCsrfState(source, manager, clock, limits);
  }

  private void admit(String digest, String expected, String client) {
    assertThat(state.admitBootstrap(digest, expected.toCharArray(), client))
      .isEqualTo(BrowserCsrfState.Admission.ACCEPTED);
  }

  private void bind(UUID owner, String digest, String expected) {
    char[] input = expected.toCharArray();
    try {
      new TransactionTemplate(manager).executeWithoutResult(status -> state.bindSession(owner, digest, input));
    } finally {
      assertThat(zero(input)).isTrue();
    }
  }

  private UUID owner() {
    UUID id = UUID.randomUUID();
    jdbc.update("INSERT INTO users (id,email,password_hash,created_at,legacy_access_granted) VALUES (?,?,?,?,TRUE)", id,
      "csrf-" + id + "@example.invalid", "synthetic-unused-hash", clock.instant().atOffset(ZoneOffset.UTC));
    return id;
  }

  private String session(UUID owner, boolean cookie, Instant expires) {
    String digest = digest();
    insertSession(owner, digest, cookie, expires);
    return digest;
  }

  private void insertSession(UUID owner, String digest, boolean cookie, Instant expires) {
    jdbc.update(
      "INSERT INTO auth_sessions (id,user_id,token_digest,created_at,expires_at,transport_kind) VALUES (?,?,?,?,?,?)",
      UUID.randomUUID(), owner, digest, clock.instant().atOffset(ZoneOffset.UTC), expires.atOffset(ZoneOffset.UTC),
      cookie ? "BROWSER_COOKIE" : "BEARER");
  }

  private int rows(String table) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
  }

  private int total() {
    return rows("browser_csrf_bootstraps") + rows("browser_csrf_sessions") + rows("browser_csrf_clients")
      + rows("browser_csrf_admissions");
  }

  private static boolean matches(java.util.Optional<BrowserCsrfState.StoredValue> result, String expected) {
    if (result.isEmpty())
      return false;
    try (var value = result.get()) {
      return value.useValue(chars -> expected.equals(new String(chars)));
    }
  }

  private static String digest() {
    return SessionTokenDigest.digest(UUID.randomUUID().toString());
  }

  private static String nonce() {
    return UUID.randomUUID().toString();
  }

  private static boolean zero(char[] value) {
    for (char c : value)
      if (c != 0)
        return false;
    return true;
  }

  private static boolean unavailable(Runnable action) {
    try {
      action.run();
      return false;
    } catch (RuntimeException failure) {
      return failure instanceof BrowserCsrfState.Unavailable && failure.getCause() == null
        && "Browser CSRF state unavailable".equals(failure.getMessage());
    }
  }

  private static boolean illegal(Runnable action) {
    try {
      action.run();
      return false;
    } catch (IllegalArgumentException | IllegalStateException expected) {
      return true;
    }
  }

  private static void await(CountDownLatch latch) {
    try {
      if (!latch.await(8, TimeUnit.SECONDS))
        throw new IllegalStateException("test start unavailable");
    } catch (InterruptedException failure) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("test interrupted");
    }
  }

  static final class MutableClock extends Clock {
    private volatile Instant value = Instant.parse("2030-01-01T00:00:00Z");
    void advance(long seconds) {
      value = value.plusSeconds(seconds);
    }
    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }
    @Override
    public Clock withZone(ZoneId zone) {
      return Clock.fixed(value, zone);
    }
    @Override
    public Instant instant() {
      return value;
    }
  }
}
