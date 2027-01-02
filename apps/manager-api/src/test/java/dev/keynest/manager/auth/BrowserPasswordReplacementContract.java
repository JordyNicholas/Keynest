package dev.keynest.manager.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;

import dev.keynest.manager.auth.csrf.BrowserCsrfState;
import dev.keynest.manager.auth.csrf.ReplacementCsrfFixture;
import dev.keynest.manager.security.PasswordHashingService;
import dev.keynest.manager.testing.TestAccounts;
import dev.keynest.manager.vault.VaultService;
import dev.keynest.manager.vault.VaultItemRepository;
import jakarta.persistence.EntityManager;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Arrays;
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
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.web.csrf.HttpSessionCsrfTokenRepository;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
abstract class BrowserPasswordReplacementContract {
  @Autowired
  TestAccounts accounts;
  @Autowired
  AuthService auth;
  @Autowired
  PasswordChangeService changes;
  @Autowired
  PasswordChangeTransactions legacy;
  @Autowired
  BrowserSessionTransactions core;
  @Autowired
  OwnerSessionProof proof;
  @Autowired
  AuthenticatedSessionResolver resolver;
  @Autowired
  UserAccountRepository users;
  @Autowired
  BrowserCsrfState csrf;
  @Autowired
  SessionRevocationService revocations;
  @Autowired
  JdbcTemplate jdbc;
  @Autowired
  PlatformTransactionManager manager;
  @Autowired
  DataSource source;
  @Autowired
  EntityManager em;
  @Autowired
  Clock clock;
  @Autowired
  VaultService vault;
  @Autowired
  VaultItemRepository items;
  @MockitoSpyBean
  PasswordHashingService passwords;
  @MockitoSpyBean
  AuthSessionRepository sessions;
  AuthService.AuthResponse bearer;
  AuthenticatedSession browser;
  String password;
  String next;

  @BeforeEach
  void disposableState() {
    for (String table : new String[]{"browser_csrf_sessions", "browser_csrf_bootstraps", "browser_csrf_admissions",
      "browser_csrf_clients", "verification_delivery_jobs", "verification_challenges", "expiry_notification_outbox",
      "vault_items", "auth_sessions", "users"})
      jdbc.update("DELETE FROM " + table);
    password = UUID.randomUUID() + "Aa1!";
    next = UUID.randomUUID() + "Bb2@";
    bearer = accounts.register("replace-" + UUID.randomUUID() + "@example.invalid", password);
    String digest = SessionTokenDigest.digest(UUID.randomUUID().toString());
    sessions.saveAndFlush(AuthSession.browserCookie(UUID.randomUUID(), bearer.userId(), digest,
      Instant.now().plusSeconds(600), Instant.now()));
    var setup = new TransactionTemplate(manager);
    setup.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    setup.executeWithoutResult(
      tx -> csrf.bindSession(bearer.userId(), digest, UUID.randomUUID().toString().toCharArray()));
    browser = resolver.resolve(digest, SessionTransport.BROWSER_COOKIE).orElseThrow();
  }

  @Test
  void replacementRotatesBothAuthoritiesAndCsrfWithoutTouchingVaultOrOtherOwners() {
    var other = accounts.register("other-" + UUID.randomUUID() + "@example.invalid", UUID.randomUUID() + "Aa1!");
    var owner = users.findById(bearer.userId()).orElseThrow();
    var item = vault.create(owner,
      new VaultService.CreateVaultItemRequest("disposable", null, null, null, true, null, 30, 14));
    byte[] envelope = items.findById(item.id()).orElseThrow().getEnvelopeBytes().clone();
    String secret = vault.reveal(owner, item.id()).password();
    char[] before;
    try (var stored = csrf.loadSession(browser.digest()).orElseThrow()) {
      before = stored.useValue(char[]::clone);
    }
    var made = new AtomicReference<char[]>();
    char[] current = password.toCharArray(), replacement = next.toCharArray();
    try (var grant = changes.changeBrowser(browser, current, replacement, nonce(made))) {
      var binding = grant.session();
      assertThat(binding.ownerId().equals(browser.ownerId()) && binding.transport() == SessionTransport.BROWSER_COOKIE
        && !binding.digest().equals(browser.digest())).isTrue();
      assertThat(resolver.resolve(browser.digest(), SessionTransport.BROWSER_COOKIE).isEmpty()).isTrue();
      assertThat(status(() -> auth.requireUser(bearer.token()))).isEqualTo(401);
      assertThat(count("auth_sessions")).isEqualTo(1);
      assertThat(csrf.loadSession(browser.digest()).isEmpty()).isTrue();
      try (var stored = csrf.loadSession(binding.digest()).orElseThrow()) {
        boolean changed = stored.useValue(value -> !Arrays.equals(value, before));
        assertThat(changed).isTrue();
      }
      boolean delivered = grant
        .useCredential(value -> SessionTokenDigest.digest(new String(value)).equals(binding.digest()));
      assertThat(delivered).isTrue();
      boolean closed = false;
      try {
        grant.useCredential(value -> true);
      } catch (RuntimeException expected) {
        closed = true;
      }
      assertThat(closed).isTrue();
      assertThat(Arrays.equals(items.findById(item.id()).orElseThrow().getEnvelopeBytes(), envelope)
        && vault.reveal(owner, item.id()).password().equals(secret)).isTrue();
      assertThat(auth.requireUser(other.token()).getId().equals(other.userId())).isTrue();
      assertThat(status(() -> auth.login(bearer.email(), password))).isEqualTo(401);
      assertThat(auth.login(bearer.email(), next).userId().equals(bearer.userId())).isTrue();
    } finally {
      Arrays.fill(before, '\0');
      Arrays.fill(envelope, (byte) 0);
    }
    assertThat(cleared(current) && cleared(replacement) && cleared(made.get())).isTrue();
  }

  @Test
  void passwordVerificationAndNewHashAreOutsideLocksAndNonceGenerationIsInsideIssuance() {
    var verified = new AtomicInteger();
    var hashed = new AtomicInteger();
    doAnswer(call -> {
      assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
      verified.incrementAndGet();
      return call.callRealMethod();
    }).when(passwords).verifyAndClear(any(), any(), anyString());
    doAnswer(call -> {
      assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
      hashed.incrementAndGet();
      return call.callRealMethod();
    }).when(passwords).hashAndClear(any(), any());
    try (var grant = changes.changeBrowser(browser, password.toCharArray(), next.toCharArray(),
      nonce(new AtomicReference<>()))) {
      assertThat(
        verified.get() == 1 && hashed.get() == 1 && grant.session().transport() == SessionTransport.BROWSER_COOKIE)
        .isTrue();
    }
  }

  @Test
  void wrongProofNeverHashesTheReplacementAndClearsBothInputs() {
    var hashed = new AtomicInteger();
    doAnswer(call -> {
      hashed.incrementAndGet();
      return call.callRealMethod();
    }).when(passwords).hashAndClear(any(), any());
    char[] current = UUID.randomUUID().toString().toCharArray(), replacement = next.toCharArray();
    assertThat(status(() -> changes.changeBrowser(browser, current, replacement, nonce(new AtomicReference<>()))))
      .isEqualTo(403);
    assertThat(hashed.get() == 0 && cleared(current) && cleared(replacement)).isTrue();
    unchanged();
  }

  @Test
  void bearerNullWrongOwnerAndWrongNamespaceCannotEnterTheCookiePath() {
    var bearerState = resolver.resolve(SessionTokenDigest.digest(bearer.token()), SessionTransport.BEARER)
      .orElseThrow();
    for (var acting : new AuthenticatedSession[]{null, bearerState,
      new AuthenticatedSession(UUID.randomUUID(), browser.digest(), browser.expiresAt(), browser.transport()),
      new AuthenticatedSession(browser.ownerId(), SessionTokenDigest.digest(bearer.token()), browser.expiresAt(),
        browser.transport()),
      new AuthenticatedSession(browser.ownerId(), browser.digest(), Instant.now().minusSeconds(1),
        browser.transport())}) {
      char[] current = password.toCharArray(), replacement = next.toCharArray();
      assertThat(status(() -> changes.changeBrowser(acting, current, replacement, nonce(new AtomicReference<>()))))
        .isEqualTo(401);
      assertThat(cleared(current) && cleared(replacement)).isTrue();
    }
    unchanged();
  }

  @Test
  void expiredActingSessionAfterNewHashRefusesBeforeMutation() {
    doAnswer(call -> {
      String result = (String) call.callRealMethod();
      jdbc.update("UPDATE auth_sessions SET expires_at = ? WHERE token_digest = ?",
        OffsetDateTime.now().minusSeconds(1), browser.digest());
      return result;
    }).when(passwords).hashAndClear(any(), any());
    assertThat(status(
      () -> changes.changeBrowser(browser, password.toCharArray(), next.toCharArray(), nonce(new AtomicReference<>()))))
      .isEqualTo(401);
    assertThat(count("auth_sessions")).isEqualTo(2);
    assertThat(passwords.verify(dev.keynest.manager.security.PasswordHashingService.Work.startup(), password,
      users.findById(bearer.userId()).orElseThrow().getPasswordHash())).isTrue();
  }

  @Test
  void credentialChangedAfterNewHashIsNotOverwritten() {
    String changed = passwords.hash(dev.keynest.manager.security.PasswordHashingService.Work.startup(),
      UUID.randomUUID() + "Zz3#");
    doAnswer(call -> {
      String result = (String) call.callRealMethod();
      jdbc.update("UPDATE users SET password_hash = ? WHERE id = ?", changed, browser.ownerId());
      return result;
    }).when(passwords).hashAndClear(any(), any());
    assertThat(status(
      () -> changes.changeBrowser(browser, password.toCharArray(), next.toCharArray(), nonce(new AtomicReference<>()))))
      .isEqualTo(401);
    assertThat(users.findById(bearer.userId()).orElseThrow().getPasswordHash().equals(changed)).isTrue();
    assertThat(count("auth_sessions")).isEqualTo(2);
  }

  @Test
  void nonceFailureRollsBackTheHashEveryOldSessionAndCsrfBinding() {
    char[] current = password.toCharArray(), replacement = next.toCharArray();
    assertThat(status(() -> changes.changeBrowser(browser, current, replacement, () -> {
      throw new IllegalStateException(UUID.randomUUID().toString());
    }))).isEqualTo(503);
    assertThat(cleared(current) && cleared(replacement)).isTrue();
    unchanged();
  }

  @Test
  void insertFailureBeforeNonceGenerationRestoresThePriorCredentialAndAuthority() {
    var generated = new AtomicInteger();
    doThrow(new IllegalStateException(UUID.randomUUID().toString())).when(sessions)
      .saveAndFlush(any(AuthSession.class));
    assertThat(status(() -> changes.changeBrowser(browser, password.toCharArray(), next.toCharArray(), () -> {
      generated.incrementAndGet();
      return new char[0];
    }))).isEqualTo(503);
    assertThat(generated.get()).isZero();
    unchanged();
  }

  @Test
  void realCapacityRefusalAfterDeletionRollsBackTheHashAndSessions() {
    var other = accounts.register("capacity-" + UUID.randomUUID() + "@example.invalid", UUID.randomUUID() + "Aa1!");
    String digest = SessionTokenDigest.digest(UUID.randomUUID().toString());
    sessions.saveAndFlush(AuthSession.browserCookie(UUID.randomUUID(), other.userId(), digest,
      Instant.now().plusSeconds(600), Instant.now()));
    var setup = new TransactionTemplate(manager);
    setup.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    setup
      .executeWithoutResult(tx -> csrf.bindSession(other.userId(), digest, UUID.randomUUID().toString().toCharArray()));
    var limited = new BrowserSessionTransactions(users, sessions, em,
      ReplacementCsrfFixture.oneSession(source, manager, clock), clock, manager, proof,
      org.mockito.Mockito.mock(dev.keynest.manager.auth.secondfactor.SecondFactorService.class),
      org.mockito.Mockito.mock(dev.keynest.manager.runtoken.RunTokens.class),
      org.mockito.Mockito.mock(dev.keynest.manager.helper.HelperEndings.class));
    var service = new PasswordChangeService(auth, passwords, legacy, proof, limited);
    var made = new AtomicReference<char[]>();
    assertThat(status(() -> service.changeBrowser(browser, password.toCharArray(), next.toCharArray(), nonce(made))))
      .isEqualTo(503);
    assertThat(cleared(made.get())).isTrue();
    unchanged();
    assertThat(auth.requireUser(other.token()).getId().equals(other.userId())).isTrue();
  }

  @Test
  void ambientTransactionRefusesWithoutNewHashOrNonceAndClearsInputs() {
    char[] current = password.toCharArray(), replacement = next.toCharArray();
    var generated = new AtomicInteger();
    new TransactionTemplate(manager)
      .executeWithoutResult(tx -> assertThat(status(() -> changes.changeBrowser(browser, current, replacement, () -> {
        generated.incrementAndGet();
        return new char[0];
      }))).isEqualTo(503));
    assertThat(generated.get() == 0 && cleared(current) && cleared(replacement)).isTrue();
    unchanged();
  }

  @Test
  void legacyUnverifiedShortProofAndFifteenCodePointReplacementRemainSupported() {
    password = UUID.randomUUID().toString().substring(0, 6);
    jdbc.update(
      "UPDATE users SET password_hash = ?, email_verified_at = NULL, legacy_access_granted = TRUE WHERE id = ?",
      passwords.hash(dev.keynest.manager.security.PasswordHashingService.Work.startup(), password), bearer.userId());
    next = "🔑".repeat(15);
    try (var grant = changes.changeBrowser(browser, password.toCharArray(), next.toCharArray(),
      nonce(new AtomicReference<>()))) {
      assertThat(grant.session().ownerId().equals(bearer.userId())).isTrue();
    }
    assertThat(auth.login(bearer.email(), next).userId().equals(bearer.userId())).isTrue();
  }

  @Test
  void grantOutputFailureClosesCustodyButDoesNotRollBackCommittedReplacement() {
    try (var grant = changes.changeBrowser(browser, password.toCharArray(), next.toCharArray(),
      nonce(new AtomicReference<>()))) {
      boolean refused = false;
      try {
        grant.useCredential(value -> {
          throw new IllegalStateException(UUID.randomUUID().toString());
        });
      } catch (RuntimeException failure) {
        refused = "Browser session credential unavailable".equals(failure.getMessage()) && failure.getCause() == null;
      }
      assertThat(refused).isTrue();
    }
    assertThat(count("auth_sessions")).isEqualTo(1);
    assertThat(passwords.verify(dev.keynest.manager.security.PasswordHashingService.Work.startup(), next,
      users.findById(bearer.userId()).orElseThrow().getPasswordHash())).isTrue();
    assertThat(status(() -> auth.requireUser(bearer.token()))).isEqualTo(401);
  }

  @Test
  void independentlyAdmittedCompetingChangesCannotBothCommit() throws Exception {
    var ready = new CountDownLatch(2);
    var release = new CountDownLatch(1);
    doAnswer(call -> {
      String value = (String) call.callRealMethod();
      ready.countDown();
      await(release);
      return value;
    }).when(passwords).hashAndClear(any(), any());
    var independent = new PasswordChangeService(auth, passwords, legacy, proof, core);
    try (var pool = Executors.newFixedThreadPool(2)) {
      var first = pool.submit(() -> replace(changes));
      var second = pool.submit(() -> replace(independent));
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
    assertThat(count("auth_sessions")).isEqualTo(1);
  }

  @Test
  void competingRevocationAndChangeCannotBothUseOldAuthority() throws Exception {
    var ready = new CountDownLatch(2);
    var release = new CountDownLatch(1);
    doAnswer(call -> {
      boolean value = (boolean) call.callRealMethod();
      ready.countDown();
      await(release);
      return value;
    }).when(passwords).verifyAndClear(any(), any(), anyString());
    try (var pool = Executors.newFixedThreadPool(2)) {
      var first = pool.submit(() -> replace(changes));
      var second = pool.submit(() -> status(() -> revocations.revokeAuthenticated(browser, password.toCharArray())));
      try {
        await(ready);
      } finally {
        release.countDown();
      }
      int one = first.get(15, TimeUnit.SECONDS), two = second.get(15, TimeUnit.SECONDS);
      assertThat((one == 200 && two == 401) || (one == 401 && two == 200)).isTrue();
      assertThat(count("auth_sessions")).isEqualTo(one == 200 ? 1 : 0);
    } finally {
      release.countDown();
    }
  }

  @Test
  void loginThatVerifiedTheOldHashBeforeReplacementCannotIssueAfterIt() throws Exception {
    var ready = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    doAnswer(call -> {
      boolean value = (boolean) call.callRealMethod();
      ready.countDown();
      await(release);
      return value;
    }).when(passwords).verify(any(), anyString(), anyString());
    try (var pool = Executors.newSingleThreadExecutor()) {
      // The retained bearer login uses the normal READ_COMMITTED installation contract.
      // Keep the pool repeatable-read for the typed replacement, whose own transaction must override it.
      var bearerLogin = new TransactionTemplate(manager);
      bearerLogin.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
      var login = pool
        .submit(() -> status(() -> bearerLogin.executeWithoutResult(tx -> auth.login(bearer.email(), password))));
      try {
        await(ready);
        assertThat(replace(changes)).isEqualTo(200);
      } finally {
        release.countDown();
      }
      assertThat(login.get(15, TimeUnit.SECONDS)).isEqualTo(401);
    } finally {
      release.countDown();
    }
    assertThat(count("auth_sessions")).isEqualTo(1);
  }

  protected Supplier<char[]> nonce(AtomicReference<char[]> made) {
    return () -> {
      assertThat(TransactionSynchronizationManager.isActualTransactionActive()
        && !TransactionSynchronizationManager.isCurrentTransactionReadOnly()).isTrue();
      var request = new MockHttpServletRequest();
      char[] value = new HttpSessionCsrfTokenRepository().generateToken(request).getToken().toCharArray();
      assertThat(request.getSession(false) == null).isTrue();
      made.set(value);
      return value;
    };
  }
  protected int replace(PasswordChangeService service) {
    return status(() -> {
      try (var grant = service.changeBrowser(browser, password.toCharArray(), next.toCharArray(),
        nonce(new AtomicReference<>()))) {
        grant.session();
      }
    });
  }
  private void unchanged() {
    assertThat(count("auth_sessions")).isEqualTo(2);
    assertThat(passwords.verify(dev.keynest.manager.security.PasswordHashingService.Work.startup(), password,
      users.findById(bearer.userId()).orElseThrow().getPasswordHash())).isTrue();
    assertThat(resolver.resolve(browser.digest(), SessionTransport.BROWSER_COOKIE).isPresent()).isTrue();
    try (var stored = csrf.loadSession(browser.digest()).orElseThrow()) {
      assertThat(stored != null).isTrue();
    }
  }
  protected long count(String table) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM " + table + " WHERE user_id = ?", Long.class, bearer.userId());
  }
  protected static int status(Runnable work) {
    try {
      work.run();
      return 200;
    } catch (RuntimeException failure) {
      return failure instanceof ResponseStatusException response ? response.getStatusCode().value() : 500;
    }
  }
  private static boolean cleared(char[] value) {
    return value != null && Arrays.equals(value, new char[value.length]);
  }
  protected static void await(CountDownLatch latch) throws InterruptedException {
    if (!latch.await(10, TimeUnit.SECONDS))
      throw new IllegalStateException("Coordination timed out");
  }
}
