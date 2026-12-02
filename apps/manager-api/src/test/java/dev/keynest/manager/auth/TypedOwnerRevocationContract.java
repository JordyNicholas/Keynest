package dev.keynest.manager.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doCallRealMethod;

import dev.keynest.manager.auth.csrf.BrowserCsrfState;
import dev.keynest.manager.security.PasswordHashingService;
import dev.keynest.manager.testing.TestAccounts;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
abstract class TypedOwnerRevocationContract {
  @Autowired
  TestAccounts accounts;
  @Autowired
  AuthService auth;
  @Autowired
  AuthenticatedSessionResolver resolver;
  @Autowired
  SessionRevocationService revocation;
  @Autowired
  SessionRevocationTransactions mutations;
  @Autowired
  OwnerSessionProof proof;
  @Autowired
  AuthSessionRepository sessions;
  @Autowired
  UserAccountRepository users;
  @Autowired
  BrowserCsrfState csrf;
  @Autowired
  JdbcTemplate jdbc;
  @Autowired
  PlatformTransactionManager manager;
  @MockitoSpyBean
  PasswordHashingService passwords;
  AuthService.AuthResponse bearer;
  AuthenticatedSession browser;
  String password;

  @BeforeEach
  void disposableState() {
    for (String table : new String[]{"browser_csrf_sessions", "browser_csrf_bootstraps", "browser_csrf_admissions",
      "browser_csrf_clients", "verification_delivery_jobs", "verification_challenges", "expiry_notification_outbox",
      "vault_items", "auth_sessions", "users"})
      jdbc.update("DELETE FROM " + table);
    password = UUID.randomUUID() + "Aa1!";
    bearer = accounts.register("owner-" + UUID.randomUUID() + "@example.invalid", password);
    String digest = SessionTokenDigest.digest(UUID.randomUUID().toString());
    sessions.saveAndFlush(AuthSession.browserCookie(UUID.randomUUID(), bearer.userId(), digest,
      Instant.now().plusSeconds(600), Instant.now()));
    var setup = new TransactionTemplate(manager);
    setup.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_READ_COMMITTED);
    setup.executeWithoutResult(
      status -> csrf.bindSession(bearer.userId(), digest, UUID.randomUUID().toString().toCharArray()));
    browser = resolver.resolve(digest, SessionTransport.BROWSER_COOKIE).orElseThrow();
  }

  @Test
  void cookieProofRevokesEveryOwnerTransportAndBindingWhileOtherOwnerRemainsUsable() {
    var other = accounts.register("other-" + UUID.randomUUID() + "@example.invalid", UUID.randomUUID() + "Aa1!");
    String originalHash = users.findById(bearer.userId()).orElseThrow().getPasswordHash();
    char[] candidate = password.toCharArray();
    revocation.revokeAuthenticated(browser, candidate);
    assertThat(cleared(candidate)).isTrue();
    assertThat(count("auth_sessions", bearer.userId())).isZero();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM browser_csrf_sessions", Long.class)).isZero();
    assertThat(auth.requireUser(other.token()).getId().equals(other.userId())).isTrue();
    assertThat(users.findById(bearer.userId()).orElseThrow().getPasswordHash().equals(originalHash)).isTrue();
    assertThat(auth.login(bearer.email(), password).userId().equals(bearer.userId())).isTrue();
  }

  @Test
  void typedBearerUsesTheSameOwnerWideMutationWithoutCookieFallback() {
    var acting = resolver.resolve(SessionTokenDigest.digest(bearer.token()), SessionTransport.BEARER).orElseThrow();
    revocation.revokeAuthenticated(acting, password.toCharArray());
    assertThat(count("auth_sessions", bearer.userId())).isZero();
    assertThat(resolver.resolve(browser.digest(), SessionTransport.BROWSER_COOKIE).isEmpty()).isTrue();
  }

  @Test
  void wrongPasswordAndInvalidBufferRefuseAndClearWithoutMutation() {
    char[] wrong = UUID.randomUUID().toString().toCharArray();
    assertThat(status(() -> revocation.revokeAuthenticated(browser, wrong))).isEqualTo(403);
    assertThat(cleared(wrong)).isTrue();
    char[] large = new char[32769];
    Arrays.fill(large, 'x');
    assertThat(status(() -> revocation.revokeAuthenticated(browser, large))).isEqualTo(400);
    assertThat(cleared(large)).isTrue();
    assertThat(count("auth_sessions", bearer.userId())).isEqualTo(2);
  }

  @Test
  void wrongOwnerNamespaceMissingOrExpiredSnapshotCannotReachPasswordWork() {
    var work = observePasswordWork();
    for (var acting : new AuthenticatedSession[]{null,
      new AuthenticatedSession(UUID.randomUUID(), browser.digest(), browser.expiresAt(), browser.transport()),
      new AuthenticatedSession(browser.ownerId(), browser.digest(), browser.expiresAt(), SessionTransport.BEARER),
      new AuthenticatedSession(browser.ownerId(), "malformed internal digest", browser.expiresAt(),
        browser.transport()),
      new AuthenticatedSession(browser.ownerId(), SessionTokenDigest.digest(UUID.randomUUID().toString()),
        browser.expiresAt(), browser.transport()),
      new AuthenticatedSession(browser.ownerId(), browser.digest(), Instant.now().minusSeconds(1),
        browser.transport())}) {
      char[] candidate = password.toCharArray();
      assertThat(status(() -> revocation.revokeAuthenticated(acting, candidate))).isEqualTo(401);
      assertThat(cleared(candidate)).isTrue();
    }
    assertThat(work.get()).isZero();
    assertThat(count("auth_sessions", bearer.userId())).isEqualTo(2);
  }

  @Test
  void changedPersistedExpiryAndNamespaceRefuseBeforeHashing() {
    var work = observePasswordWork();
    jdbc.update("UPDATE auth_sessions SET expires_at = ? WHERE token_digest = ?", OffsetDateTime.now().minusSeconds(1),
      browser.digest());
    assertThat(status(() -> revocation.revokeAuthenticated(browser, password.toCharArray()))).isEqualTo(401);
    jdbc.update("UPDATE auth_sessions SET expires_at = ?, transport_kind = 'BEARER' WHERE token_digest = ?",
      OffsetDateTime.now().plusMinutes(10), browser.digest());
    assertThat(status(() -> revocation.revokeAuthenticated(browser, password.toCharArray()))).isEqualTo(401);
    assertThat(work.get()).isZero();
  }

  @Test
  void eligibilityConstraintIsRetainedAndAnUnverifiedLegacyOwnerCanStillRevoke() {
    boolean refused = false;
    try {
      jdbc.update("UPDATE users SET email_verified_at = NULL, legacy_access_granted = FALSE WHERE id = ?",
        bearer.userId());
    } catch (org.springframework.dao.DataIntegrityViolationException expected) {
      refused = true;
    }
    assertThat(refused).isTrue();
    jdbc.update("UPDATE users SET email_verified_at = NULL, legacy_access_granted = TRUE WHERE id = ?",
      bearer.userId());
    revocation.revokeAuthenticated(browser, password.toCharArray());
    assertThat(count("auth_sessions", bearer.userId())).isZero();
  }

  @Test
  void hashWorkAndMutationCallbackRunOutsideTheReadAndOwnerTransactions() {
    var work = observePasswordWork();
    var callbacks = new AtomicInteger();
    char[] candidate = password.toCharArray();
    boolean verified = proof.verify(browser, candidate, hash -> {
      if (!TransactionSynchronizationManager.isActualTransactionActive()
        && users.findById(browser.ownerId()).orElseThrow().getPasswordHash().equals(hash))
        callbacks.incrementAndGet();
      return true;
    });
    assertThat(verified && work.get() == 1 && callbacks.get() == 1 && cleared(candidate)).isTrue();
  }

  @Test
  void ambientTransactionRefusesBeforeHashWorkAndClearsTheInput() {
    var work = observePasswordWork();
    char[] candidate = password.toCharArray();
    new TransactionTemplate(manager).executeWithoutResult(
      tx -> assertThat(status(() -> revocation.revokeAuthenticated(browser, candidate))).isEqualTo(503));
    assertThat(work.get() == 0 && cleared(candidate)).isTrue();
    assertThat(count("auth_sessions", bearer.userId())).isEqualTo(2);
  }

  @Test
  void sessionRemovedAfterPasswordProofCannotRevokeOtherAuthority() {
    afterProof(() -> jdbc.update("DELETE FROM auth_sessions WHERE token_digest = ?", browser.digest()));
    assertThat(status(() -> revocation.revokeAuthenticated(browser, password.toCharArray()))).isEqualTo(401);
    assertThat(auth.requireUser(bearer.token()).getId().equals(bearer.userId())).isTrue();
  }

  @Test
  void expiryAndNamespaceChangesAfterProofRefuseUnderTheOwnerLock() {
    afterProof(
      () -> jdbc.update("UPDATE auth_sessions SET transport_kind = 'BEARER' WHERE token_digest = ?", browser.digest()));
    assertThat(status(() -> revocation.revokeAuthenticated(browser, password.toCharArray()))).isEqualTo(401);
    jdbc.update("UPDATE auth_sessions SET transport_kind = 'BROWSER_COOKIE' WHERE token_digest = ?", browser.digest());
    afterProof(() -> jdbc.update("UPDATE auth_sessions SET expires_at = ? WHERE token_digest = ?",
      OffsetDateTime.now().minusSeconds(1), browser.digest()));
    assertThat(status(() -> revocation.revokeAuthenticated(browser, password.toCharArray()))).isEqualTo(401);
    assertThat(count("auth_sessions", bearer.userId())).isEqualTo(2);
  }

  @Test
  void changedHashAfterProofRefusesAndPreservesTheReplacementCredential() {
    String changed = passwords.hash(dev.keynest.manager.security.PasswordHashingService.Work.startup(),
      UUID.randomUUID() + "Aa1!");
    afterProof(() -> jdbc.update("UPDATE users SET password_hash = ? WHERE id = ?", changed, bearer.userId()));
    assertThat(status(() -> revocation.revokeAuthenticated(browser, password.toCharArray()))).isEqualTo(401);
    assertThat(users.findById(bearer.userId()).orElseThrow().getPasswordHash().equals(changed)).isTrue();
    assertThat(count("auth_sessions", bearer.userId())).isEqualTo(2);
  }

  @Test
  void ownerMutationRollsBackSessionAndBindingDeletionTogether() {
    String hash = users.findById(bearer.userId()).orElseThrow().getPasswordHash();
    try {
      var rollback = new TransactionTemplate(manager);
      rollback.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_READ_COMMITTED);
      rollback.executeWithoutResult(tx -> {
        mutations.revokeAuthenticated(browser, hash);
        throw new IllegalStateException("Disposable rollback");
      });
    } catch (IllegalStateException expected) {
      assertThat("Disposable rollback".equals(expected.getMessage())).isTrue();
    }
    assertThat(count("auth_sessions", bearer.userId())).isEqualTo(2);
    try (var stored = csrf.loadSession(browser.digest()).orElseThrow()) {
      assertThat(stored != null).isTrue();
    }
  }

  @Test
  void finalSessionCheckRequiresAWritableTransaction() {
    boolean refused = false;
    try {
      proof.current(browser, "untrusted snapshot");
    } catch (IllegalStateException expected) {
      refused = "Owner session check requires a writable owner transaction".equals(expected.getMessage());
    }
    assertThat(refused).isTrue();
    var readOnly = new TransactionTemplate(manager);
    readOnly.setReadOnly(true);
    readOnly.executeWithoutResult(tx -> {
      boolean denied = false;
      try {
        proof.current(browser, "untrusted snapshot");
      } catch (IllegalStateException expected) {
        denied = "Owner session check requires a writable owner transaction".equals(expected.getMessage());
      }
      assertThat(denied).isTrue();
    });
  }

  @Test
  void finalSessionCheckRefusesARepeatableReadSnapshot() {
    var repeatable = new TransactionTemplate(manager);
    repeatable.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_REPEATABLE_READ);
    String hash = users.findById(bearer.userId()).orElseThrow().getPasswordHash();
    repeatable.executeWithoutResult(tx -> {
      boolean refused = false;
      try {
        proof.current(browser, hash);
      } catch (IllegalStateException failure) {
        refused = "Owner session proof unavailable".equals(failure.getMessage()) && failure.getCause() == null;
      }
      assertThat(refused).isTrue();
    });
    assertThat(count("auth_sessions", bearer.userId())).isEqualTo(2);
  }

  @Test
  void jdbcParameterTraceControlSeesItsMarkerButNotTypedProofOrRevocationSecrets() {
    var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger("org.springframework.jdbc.core");
    var previous = logger.getLevel();
    boolean additive = logger.isAdditive();
    var captured = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
    captured.start();
    logger.addAppender(captured);
    logger.setAdditive(false);
    logger.setLevel(ch.qos.logback.classic.Level.TRACE);
    try {
      String marker = UUID.randomUUID().toString();
      jdbc.queryForObject("SELECT CAST(? AS VARCHAR(128))", String.class, marker);
      assertThat(captured.list.stream().anyMatch(event -> event.getFormattedMessage().contains(marker))).isTrue();
      captured.list.clear();
      String hash = users.findById(bearer.userId()).orElseThrow().getPasswordHash();
      revocation.revokeAuthenticated(browser, password.toCharArray());
      boolean leaked = captured.list.stream().map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage)
        .anyMatch(message -> message.contains(browser.digest()) || message.contains(browser.ownerId().toString())
          || message.contains(hash) || message.contains(password) || message.contains(bearer.token()));
      assertThat(leaked).isFalse();
    } finally {
      logger.detachAppender(captured);
      logger.setLevel(previous);
      logger.setAdditive(additive);
      captured.list.clear();
      captured.stop();
    }
  }

  @Test
  void independentWorkersCannotBothCommitFromOldOwnerAuthority() throws Exception {
    var ready = new CountDownLatch(2);
    var release = new CountDownLatch(1);
    doAnswer(call -> {
      boolean accepted = (boolean) call.callRealMethod();
      ready.countDown();
      await(release);
      return accepted;
    }).when(passwords).verifyAndClear(any(), any(), anyString());
    var independent = new SessionRevocationService(auth, passwords, mutations, proof);
    var actingBearer = resolver.resolve(SessionTokenDigest.digest(bearer.token()), SessionTransport.BEARER)
      .orElseThrow();
    try (var workers = Executors.newFixedThreadPool(2)) {
      var first = workers.submit(() -> status(() -> revocation.revokeAuthenticated(browser, password.toCharArray())));
      var second = workers
        .submit(() -> status(() -> independent.revokeAuthenticated(actingBearer, password.toCharArray())));
      try {
        await(ready);
      } finally {
        release.countDown();
      }
      int one = first.get(15, TimeUnit.SECONDS), two = second.get(15, TimeUnit.SECONDS);
      assertThat((one == 200 && two == 401) || (one == 401 && two == 200)).isTrue();
    } finally {
      release.countDown();
    }
    assertThat(count("auth_sessions", bearer.userId())).isZero();
  }

  private AtomicInteger observePasswordWork() {
    var work = new AtomicInteger();
    doAnswer(call -> {
      assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
      work.incrementAndGet();
      return call.callRealMethod();
    }).when(passwords).verifyAndClear(any(), any(), anyString());
    return work;
  }
  private void afterProof(Runnable mutation) {
    doCallRealMethod().when(passwords).verifyAndClear(any(), any(), anyString());
    doAnswer(call -> {
      boolean accepted = (boolean) call.callRealMethod();
      mutation.run();
      return accepted;
    }).when(passwords).verifyAndClear(any(), any(), anyString());
  }
  private long count(String table, UUID owner) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM " + table + " WHERE user_id = ?", Long.class, owner);
  }
  private static boolean cleared(char[] value) {
    return Arrays.equals(value, new char[value.length]);
  }
  private static int status(Runnable work) {
    try {
      work.run();
      return 200;
    } catch (RuntimeException failure) {
      return failure instanceof ResponseStatusException response ? response.getStatusCode().value() : 500;
    }
  }
  private static void await(CountDownLatch latch) throws InterruptedException {
    if (!latch.await(10, TimeUnit.SECONDS))
      throw new IllegalStateException("Coordination timed out");
  }
}
