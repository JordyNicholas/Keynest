package dev.keynest.manager.auth.csrf;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import dev.keynest.manager.http.ApiPaths;
import dev.keynest.manager.auth.AuthSession;
import dev.keynest.manager.auth.AuthSessionRepository;
import dev.keynest.manager.auth.AuthenticatedSessionResolver;
import dev.keynest.manager.auth.BrowserSessionGrant;
import dev.keynest.manager.auth.BrowserSessionTransactions;
import dev.keynest.manager.auth.SessionTokenDigest;
import dev.keynest.manager.auth.SessionTransport;
import dev.keynest.manager.auth.UserAccountRepository;
import jakarta.persistence.EntityManager;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Base64;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.web.csrf.HttpSessionCsrfTokenRepository;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

@ExtendWith(OutputCaptureExtension.class)
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
abstract class BrowserSessionTransactionsContract {
  @Autowired
  DataSource source;
  @Autowired
  PlatformTransactionManager manager;
  @Autowired
  JdbcTemplate jdbc;
  @Autowired
  UserAccountRepository users;
  @Autowired
  AuthSessionRepository sessions;
  @Autowired
  EntityManager em;
  @Autowired
  MockMvc http;
  MutableClock clock;
  BrowserCsrfState state;
  BrowserSessionTransactions issuer;

  @BeforeEach
  void disposableState() {
    for (String table : new String[]{"browser_csrf_sessions", "browser_csrf_bootstraps", "browser_csrf_admissions",
      "browser_csrf_clients", "verification_delivery_jobs", "verification_challenges", "expiry_notification_outbox",
      "vault_items", "auth_sessions", "users"})
      jdbc.update("DELETE FROM " + table);
    clock = new MutableClock();
    state = state(2);
    issuer = issuer(state, manager, sessions);
  }

  @Test
  void committedGrantIsFreshDigestOnlyAndBoundAtomicallyWithoutChangingExistingBearers() {
    var owner = owner();
    var boot = bootstrap();
    var nonce = new Nonce();
    String bearer = random();
    String bearerDigest = SessionTokenDigest.digest(bearer);
    sessions.saveAndFlush(
      new AuthSession(UUID.randomUUID(), owner.id, bearerDigest, clock.instant().plusSeconds(60), clock.instant()));
    try (var grant = issuer.issue(owner.id, owner.hash, boot.digest, nonce).orElseThrow()) {
      var binding = grant.session();
      assertThat(binding.ownerId().equals(owner.id) && binding.transport() == SessionTransport.BROWSER_COOKIE
        && binding.expiresAt().equals(clock.instant().plusSeconds(1800)) && !binding.digest().equals(boot.digest))
        .isTrue();
      assertThat(state.loadBootstrap(boot.digest).isEmpty()).isTrue();
      assertThat(zero(nonce.returned.get()) && nonce.calls.get() == 1).isTrue();
      try (var stored = state.loadSession(binding.digest()).orElseThrow()) {
        boolean matches = stored
          .useValue(value -> Arrays.equals(value, nonce.copy.get()) && !Arrays.equals(value, boot.expected));
        assertThat(matches).isTrue();
      }
      AtomicReference<char[]> borrowed = new AtomicReference<>();
      boolean valid = grant.useCredential(value -> {
        borrowed.set(value);
        byte[] bytes = Base64.getUrlDecoder().decode(new String(value));
        try {
          return bytes.length == 32 && value.length == 43 && !new String(value).equals(boot.raw)
            && SessionTokenDigest.digest(new String(value)).equals(binding.digest())
            && jdbc.queryForObject("SELECT COUNT(*) FROM auth_sessions WHERE token_digest = ?", Integer.class,
              new String(value)) == 0;
        } finally {
          Arrays.fill(bytes, (byte) 0);
        }
      });
      assertThat(valid && zero(borrowed.get())).isTrue();
      assertThat(new AuthenticatedSessionResolver(source, manager, clock)
        .resolve(binding.digest(), SessionTransport.BROWSER_COOKIE).isPresent()).isTrue();
      assertThat(new AuthenticatedSessionResolver(source, manager, clock)
        .resolve(binding.digest(), SessionTransport.BEARER).isEmpty()).isTrue();
    } finally {
      nonce.clear();
      boot.clear();
    }
    assertThat(sessions.findByTokenDigest(bearerDigest).orElseThrow().isBearer()).isTrue();
    assertThat(count("auth_sessions")).isEqualTo(2);
    assertThat(count("browser_csrf_sessions")).isEqualTo(1);
    assertThat(count("browser_csrf_admissions")).isEqualTo(1);
  }

  @Test
  void missingOwnerAndStaleHashRefuseWithoutConsumingBootstrapOrCallingGenerator() {
    var owner = owner();
    var boot = bootstrap();
    var nonce = new Nonce();
    try {
      assertThat(issuer.issue(UUID.randomUUID(), owner.hash, boot.digest, nonce).isEmpty()).isTrue();
      assertThat(issuer.issue(owner.id, "different-snapshot", boot.digest, nonce).isEmpty()).isTrue();
      assertThat(nonce.calls.get()).isZero();
      assertThat(state.loadBootstrap(boot.digest).isPresent()).isTrue();
      assertThat(count("auth_sessions")).isZero();
      try (var grant = issuer.issue(owner.id, owner.hash, boot.digest, nonce).orElseThrow()) {
        assertThat(grant.session().ownerId().equals(owner.id)).isTrue();
      }
    } finally {
      nonce.clear();
      boot.clear();
    }
  }

  @Test
  void exactBootstrapExpiryNeverSlidesOrCreatesSessionState() {
    var owner = owner();
    var boot = bootstrap();
    var nonce = new Nonce();
    clock.advance(300);
    try {
      assertThat(issuer.issue(owner.id, owner.hash, boot.digest, nonce).isEmpty()).isTrue();
      assertThat(nonce.calls.get()).isZero();
      assertThat(count("auth_sessions")).isZero();
      assertThat(count("browser_csrf_admissions")).isEqualTo(1);
    } finally {
      nonce.clear();
      boot.clear();
    }
  }

  @Test
  void consumedBootstrapCannotReplayForAnotherOwner() {
    var first = owner();
    var second = owner();
    var boot = bootstrap();
    var nonce = new Nonce();
    try {
      try (var grant = issuer.issue(first.id, first.hash, boot.digest, nonce).orElseThrow()) {
        assertThat(grant.session().ownerId().equals(first.id)).isTrue();
      }
      assertThat(issuer.issue(second.id, second.hash, boot.digest, nonce).isEmpty()).isTrue();
      assertThat(nonce.calls.get()).isEqualTo(1);
      assertThat(count("auth_sessions")).isEqualTo(1);
    } finally {
      nonce.clear();
      boot.clear();
    }
  }

  @Test
  void capacityFailureRestoresBootstrapAndClearsNonceWithoutResettingAdmissionHistory() {
    issuer = issuer(state(1), manager, sessions);
    var owner = owner();
    var first = bootstrap();
    var second = bootstrap();
    var nonce = new Nonce();
    try {
      try (var grant = issuer.issue(owner.id, owner.hash, first.digest, nonce).orElseThrow()) {
        grant.session();
      }
      assertThat(unavailable(() -> issuer.issue(owner.id, owner.hash, second.digest, nonce))).isTrue();
      assertThat(zero(nonce.returned.get())).isTrue();
      assertThat(state.loadBootstrap(second.digest).isPresent()).isTrue();
      assertThat(count("auth_sessions")).isEqualTo(1);
      assertThat(count("browser_csrf_sessions")).isEqualTo(1);
      assertThat(count("browser_csrf_admissions")).isEqualTo(2);
      assertThat(count("browser_csrf_clients")).isEqualTo(2);
    } finally {
      nonce.clear();
      first.clear();
      second.clear();
    }
  }

  @Test
  void nonceFailureRollsBackAllIssuanceAndSanitizesBeforeTransactionTrace(CapturedOutput output) {
    var owner = owner();
    var boot = bootstrap();
    String marker = random();
    var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger("org.springframework.transaction");
    var previous = logger.getLevel();
    logger.setLevel(ch.qos.logback.classic.Level.TRACE);
    try {
      assertThat(unavailable(() -> issuer.issue(owner.id, owner.hash, boot.digest, () -> {
        throw new IllegalStateException(marker);
      }))).isTrue();
      assertThat(!output.getAll().contains(marker)).isTrue();
    } finally {
      logger.setLevel(previous);
      boot.clear();
    }
    assertThat(state.loadBootstrap(boot.digest).isPresent()).isTrue();
    assertThat(count("auth_sessions") + count("browser_csrf_sessions")).isZero();
    assertThat(count("browser_csrf_admissions")).isEqualTo(1);
  }

  @Test
  void invalidReturnedNonceClearsOwnedArrayAndRestoresBootstrap() {
    var owner = owner();
    var boot = bootstrap();
    char[] invalid = new char[]{'\n'};
    try {
      assertThat(unavailable(() -> issuer.issue(owner.id, owner.hash, boot.digest, () -> invalid))).isTrue();
      assertThat(zero(invalid) && state.loadBootstrap(boot.digest).isPresent()).isTrue();
      assertThat(count("auth_sessions") + count("browser_csrf_sessions")).isZero();
    } finally {
      boot.clear();
    }
  }

  @Test
  void persistenceFailureRollsBackBeforeNonceGeneration() {
    var owner = owner();
    var boot = bootstrap();
    var nonce = new Nonce();
    var failed = org.mockito.Mockito.mock(AuthSessionRepository.class);
    org.mockito.Mockito.when(failed.saveAndFlush(org.mockito.ArgumentMatchers.any(AuthSession.class)))
      .thenThrow(new IllegalStateException(random()));
    try {
      assertThat(unavailable(() -> issuer(state, manager, failed).issue(owner.id, owner.hash, boot.digest, nonce)))
        .isTrue();
      assertThat(nonce.calls.get()).isZero();
      assertThat(state.loadBootstrap(boot.digest).isPresent()).isTrue();
      assertThat(count("auth_sessions") + count("browser_csrf_sessions")).isZero();
    } finally {
      nonce.clear();
      boot.clear();
    }
  }

  @Test
  void ambientWritableAndReadOnlyTransactionsRefuseBeforeIssuance() {
    var owner = owner();
    var boot = bootstrap();
    var nonce = new Nonce();
    try {
      for (boolean readOnly : new boolean[]{false, true}) {
        var outer = new TransactionTemplate(manager);
        outer.setReadOnly(readOnly);
        outer.executeWithoutResult(status -> {
          boolean refused = false;
          try {
            issuer.issue(owner.id, owner.hash, boot.digest, nonce);
          } catch (RuntimeException failure) {
            refused = "Browser issuance requires an independent transaction".equals(failure.getMessage());
          }
          assertThat(refused).isTrue();
        });
      }
      assertThat(nonce.calls.get()).isZero();
      assertThat(count("auth_sessions")).isZero();
      assertThat(state.loadBootstrap(boot.digest).isPresent()).isTrue();
    } finally {
      nonce.clear();
      boot.clear();
    }
  }

  @Test
  void commitUncertaintyReturnsNoGrantWithoutClaimingCommittedRowsRolledBack(CapturedOutput output) {
    var owner = owner();
    var boot = bootstrap();
    var nonce = new Nonce();
    String marker = random();
    try {
      var uncertain = completing(() -> {
        throw new IllegalStateException(marker);
      });
      assertThat(unavailable(() -> issuer(state, uncertain, sessions).issue(owner.id, owner.hash, boot.digest, nonce)))
        .isTrue();
      assertThat(!output.getAll().contains(marker) && zero(nonce.returned.get())).isTrue();
      assertThat(count("auth_sessions")).isEqualTo(1);
      assertThat(count("browser_csrf_sessions")).isEqualTo(1);
      assertThat(state.loadBootstrap(boot.digest).isEmpty()).isTrue();
      assertThat(nonce.calls.get()).isEqualTo(1);
    } finally {
      nonce.clear();
      boot.clear();
    }
  }

  @Test
  void expiryDuringCommittedCompletionRefusesGrantAndLeavesOnlyExpiredAuthority() {
    var owner = owner();
    var boot = bootstrap();
    var nonce = new Nonce();
    try {
      var slow = completing(() -> clock.advance(604800));
      assertThat(unavailable(() -> issuer(state, slow, sessions).issue(owner.id, owner.hash, boot.digest, nonce)))
        .isTrue();
      String digest = jdbc.queryForObject("SELECT token_digest FROM auth_sessions", String.class);
      assertThat(new AuthenticatedSessionResolver(source, manager, clock)
        .resolve(digest, SessionTransport.BROWSER_COOKIE).isEmpty()).isTrue();
      assertThat(state.loadSession(digest).isEmpty()).isTrue();
      assertThat(zero(nonce.returned.get())).isTrue();
    } finally {
      nonce.clear();
      boot.clear();
    }
  }

  @Test
  void reservedCookieGrantCannotAuthenticateAsBearerOrThroughCurrentCookieHttp() throws Exception {
    var owner = owner();
    var boot = bootstrap();
    var nonce = new Nonce();
    try (var grant = issuer.issue(owner.id, owner.hash, boot.digest, nonce).orElseThrow()) {
      // Keep this generated credential solely inside the callback; report only status/boolean outcomes.
      boolean refused = grant.useCredential(value -> {
        try {
          String raw = new String(value);
          var bearer = http.perform(post(ApiPaths.AUTH_ME).header("Authorization", "Bearer " + raw)).andReturn()
            .getResponse();
          var cookie = http.perform(post(ApiPaths.AUTH_ME).header("Cookie", "__Host-keynest-session=" + raw))
            .andReturn().getResponse();
          return bearer.getStatus() == 401 && cookie.getStatus() == 401 && bearer.getHeaders("Set-Cookie").isEmpty()
            && cookie.getHeaders("Set-Cookie").isEmpty();
        } catch (Exception failure) {
          return false;
        }
      });
      assertThat(refused).isTrue();
    } finally {
      nonce.clear();
      boot.clear();
    }
  }

  @Test
  void ineligibleCorruptionFixtureRefusesAndRetainsBootstrap() {
    var owner = owner();
    var boot = bootstrap();
    var nonce = new Nonce();
    jdbc.execute("ALTER TABLE users DROP CONSTRAINT ck_users_activation_eligible");
    try {
      jdbc.update("UPDATE users SET legacy_access_granted = FALSE WHERE id = ?", owner.id);
      assertThat(issuer.issue(owner.id, owner.hash, boot.digest, nonce).isEmpty()).isTrue();
      assertThat(nonce.calls.get()).isZero();
      assertThat(state.loadBootstrap(boot.digest).isPresent()).isTrue();
      assertThat(count("auth_sessions")).isZero();
    } finally {
      jdbc.update("UPDATE users SET legacy_access_granted = TRUE WHERE id = ?", owner.id);
      jdbc.execute(
        "ALTER TABLE users ADD CONSTRAINT ck_users_activation_eligible CHECK (email_verified_at IS NOT NULL OR legacy_access_granted)");
      nonce.clear();
      boot.clear();
    }
  }

  @Test
  void sameOwnerBootstrapRaceHasOneWinner() throws Exception {
    bootstrapRace(true);
  }
  @Test
  void differentOwnerBootstrapRaceHasOneWinnerWithoutDeadlock() throws Exception {
    bootstrapRace(false);
  }

  @Test
  void concurrentFinalCapacitySlotDoesNotConsumeTheLosingBootstrap() throws Exception {
    var first = owner();
    var second = owner();
    var a = bootstrap();
    var b = bootstrap();
    var small = issuer(state(1), manager, sessions);
    var start = new CountDownLatch(1);
    try (var pool = Executors.newFixedThreadPool(2)) {
      var x = pool.submit(() -> raceIssue(start, small, first, a));
      var y = pool.submit(() -> raceIssue(start, small, second, b));
      start.countDown();
      int one = x.get(20, TimeUnit.SECONDS), two = y.get(20, TimeUnit.SECONDS);
      assertThat(one + two).isEqualTo(3); // One grant=1, one capacity refusal=2.
      assertThat(count("auth_sessions")).isEqualTo(1);
      assertThat(count("browser_csrf_sessions")).isEqualTo(1);
      assertThat(count("browser_csrf_bootstraps")).isEqualTo(1);
      assertThat(count("browser_csrf_admissions")).isEqualTo(2);
    } finally {
      start.countDown();
      a.clear();
      b.clear();
    }
  }

  @Test
  void passwordChangeOrderedBeforeIssuanceRefusesOldVerifiedSnapshot() throws Exception {
    var owner = owner();
    var boot = bootstrap();
    var nonce = new Nonce();
    var locked = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    try (var pool = Executors.newFixedThreadPool(2)) {
      var changed = pool.submit(() -> new TransactionTemplate(manager).executeWithoutResult(status -> {
        users.findForPolicyUpdate(owner.id).orElseThrow();
        jdbc.update("UPDATE users SET password_hash = ? WHERE id = ?", "replacement-snapshot", owner.id);
        locked.countDown();
        await(release);
      }));
      assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();
      var issued = pool.submit(() -> issuer.issue(owner.id, owner.hash, boot.digest, nonce));
      release.countDown();
      changed.get(20, TimeUnit.SECONDS);
      assertThat(issued.get(20, TimeUnit.SECONDS).isEmpty()).isTrue();
      assertThat(nonce.calls.get()).isZero();
      assertThat(state.loadBootstrap(boot.digest).isPresent()).isTrue();
      assertThat(count("auth_sessions")).isZero();
    } finally {
      release.countDown();
      nonce.clear();
      boot.clear();
    }
  }

  @Test
  void sharedStoreDoesNotExposeBoundNonceOrMetadataToParameterTrace() {
    var owner = owner();
    String raw = random(), digest = SessionTokenDigest.digest(raw);
    char[] expected = frameworkNonce();
    var boot = new Bootstrap(raw, digest, expected.clone());
    var nonce = new Nonce();
    var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory
      .getLogger("org.springframework.jdbc.core.StatementCreatorUtils");
    var previous = logger.getLevel();
    boolean additive = logger.isAdditive();
    var privateEvents = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
    privateEvents.start();
    logger.addAppender(privateEvents);
    logger.setAdditive(false);
    logger.setLevel(ch.qos.logback.classic.Level.TRACE);
    boolean safe = false;
    try {
      assertThat(state.admitBootstrap(digest, expected, "isolated-client"))
        .isEqualTo(BrowserCsrfState.Admission.ACCEPTED);
      try (var grant = issuer.issue(owner.id, owner.hash, digest, nonce).orElseThrow()) {
        try (var stored = state.loadSession(grant.session().digest()).orElseThrow()) {
          stored.useValue(value -> true);
        }
      }
      synchronized (privateEvents) {
        safe = privateEvents.list.stream().noneMatch(event -> {
          String message = event.getFormattedMessage();
          return message.contains(new String(boot.expected)) || message.contains(new String(nonce.copy.get()))
            || message.contains(digest) || message.contains(owner.id.toString()) || message.contains(owner.hash);
        });
      }
    } finally {
      logger.detachAppender(privateEvents);
      logger.setLevel(previous);
      logger.setAdditive(additive);
      privateEvents.stop();
      synchronized (privateEvents) {
        privateEvents.list.clear();
      }
      Arrays.fill(expected, '\0');
      nonce.clear();
      boot.clear();
    }
    // Never print private events or include them as assertion values, even for the negative control.
    assertThat(safe).isTrue();
  }

  private void bootstrapRace(boolean sameOwner) throws Exception {
    var first = owner();
    var second = sameOwner ? first : owner();
    var boot = bootstrap();
    var start = new CountDownLatch(1);
    var other = issuer(state(2), manager, sessions);
    try (var pool = Executors.newFixedThreadPool(2)) {
      var x = pool.submit(() -> raceIssue(start, issuer, first, boot));
      var y = pool.submit(() -> raceIssue(start, other, second, boot));
      start.countDown();
      assertThat(x.get(20, TimeUnit.SECONDS) + y.get(20, TimeUnit.SECONDS)).isEqualTo(1);
      assertThat(count("auth_sessions")).isEqualTo(1);
      assertThat(count("browser_csrf_sessions")).isEqualTo(1);
      assertThat(count("browser_csrf_bootstraps")).isZero();
      assertThat(count("browser_csrf_admissions")).isEqualTo(1);
    } finally {
      start.countDown();
      boot.clear();
    }
  }
  private int raceIssue(CountDownLatch start, BrowserSessionTransactions active, Owner owner, Bootstrap boot) {
    await(start);
    var nonce = new Nonce();
    try {
      var result = active.issue(owner.id, owner.hash, boot.digest, nonce);
      if (result.isEmpty())
        return 0;
      try (var grant = result.orElseThrow()) {
        grant.session();
        return 1;
      }
    } catch (BrowserSessionTransactions.Unavailable fixed) {
      return 2;
    } finally {
      nonce.clear();
    }
  }
  private BrowserSessionTransactions issuer(BrowserCsrfState csrf, PlatformTransactionManager tx,
    AuthSessionRepository storage) {
    return new BrowserSessionTransactions(users, storage, em, csrf, clock, tx,
      org.mockito.Mockito.mock(dev.keynest.manager.auth.OwnerSessionProof.class),
      org.mockito.Mockito.mock(dev.keynest.manager.auth.secondfactor.SecondFactorService.class),
      org.mockito.Mockito.mock(dev.keynest.manager.runtoken.RunTokens.class),
      org.mockito.Mockito.mock(dev.keynest.manager.helper.HelperEndings.class));
  }
  private BrowserCsrfState state(int capacity) {
    return new BrowserCsrfState(source, manager, clock,
      new BrowserCsrfState.Limits(16, capacity, 32, 64, 10, 120, 200));
  }
  private PlatformTransactionManager completing(Runnable afterCommit) {
    return new PlatformTransactionManager() {
      public TransactionStatus getTransaction(TransactionDefinition definition) {
        return manager.getTransaction(definition);
      }
      public void rollback(TransactionStatus status) {
        manager.rollback(status);
      }
      public void commit(TransactionStatus status) {
        manager.commit(status);
        afterCommit.run();
      }
    };
  }
  private Owner owner() {
    UUID id = UUID.randomUUID();
    String hash = "synthetic-snapshot-" + UUID.randomUUID();
    jdbc.update("INSERT INTO users (id,email,password_hash,created_at,legacy_access_granted) VALUES (?,?,?,?,TRUE)", id,
      "cookie-" + id + "@example.invalid", hash, OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC));
    return new Owner(id, hash);
  }
  private Bootstrap bootstrap() {
    String raw = random(), digest = SessionTokenDigest.digest(raw);
    char[] expected = frameworkNonce();
    char[] copy = expected.clone();
    assertThat(state.admitBootstrap(digest, expected, "client-" + UUID.randomUUID()))
      .isEqualTo(BrowserCsrfState.Admission.ACCEPTED);
    assertThat(zero(expected)).isTrue();
    return new Bootstrap(raw, digest, copy);
  }
  private int count(String table) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
  }
  private static char[] frameworkNonce() {
    var request = new MockHttpServletRequest();
    char[] expected = new HttpSessionCsrfTokenRepository().generateToken(request).getToken().toCharArray();
    assertThat(request.getSession(false) == null).isTrue();
    return expected;
  }
  private static String random() {
    byte[] bytes = new byte[32];
    new java.security.SecureRandom().nextBytes(bytes);
    try {
      return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    } finally {
      Arrays.fill(bytes, (byte) 0);
    }
  }
  private static boolean zero(char[] value) {
    for (char c : value)
      if (c != 0)
        return false;
    return true;
  }
  private static boolean unavailable(Runnable work) {
    try {
      work.run();
      return false;
    } catch (RuntimeException failure) {
      return failure instanceof BrowserSessionTransactions.Unavailable
        && "Browser issuance unavailable".equals(failure.getMessage()) && failure.getCause() == null;
    }
  }
  private static void await(CountDownLatch latch) {
    try {
      if (!latch.await(10, TimeUnit.SECONDS))
        throw new IllegalStateException("Coordination timed out");
    } catch (InterruptedException stopped) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Coordination interrupted");
    }
  }
  private record Owner(UUID id, String hash) {
    @Override
    public String toString() {
      return "IssuanceOwner[redacted]";
    }
  }
  private record Bootstrap(String raw, String digest, char[] expected) {
    void clear() {
      Arrays.fill(expected, '\0');
    }
    @Override
    public String toString() {
      return "IssuanceBootstrap[redacted]";
    }
  }
  private static class Nonce implements Supplier<char[]> {
    final AtomicInteger calls = new AtomicInteger();
    final AtomicReference<char[]> returned = new AtomicReference<>();
    final AtomicReference<char[]> copy = new AtomicReference<>();
    public char[] get() {
      calls.incrementAndGet();
      char[] value = frameworkNonce();
      returned.set(value);
      clear();
      copy.set(value.clone());
      return value;
    }
    void clear() {
      if (copy.get() != null)
        Arrays.fill(copy.get(), '\0');
    }
  }
  private static class MutableClock extends Clock {
    private volatile Instant now = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
    void advance(long seconds) {
      now = now.plusSeconds(seconds);
    }
    public Instant instant() {
      return now;
    }
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }
    public Clock withZone(ZoneId zone) {
      return this;
    }
  }
}
