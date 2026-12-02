package dev.keynest.manager.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import dev.keynest.manager.auth.verification.VerificationDelivery;
import dev.keynest.manager.auth.verification.VerificationMail;
import dev.keynest.manager.auth.verification.VerificationRequest.OwnerBinding;
import dev.keynest.manager.auth.verification.VerificationRequest.Purpose;
import dev.keynest.manager.auth.verification.VerificationStore;
import dev.keynest.manager.security.PasswordHashingService;
import dev.keynest.manager.vault.VaultItemRepository;
import dev.keynest.manager.vault.VaultService;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

/** Typed service contracts on both databases, including a deliberately repeatable-read PostgreSQL pool. */
abstract class BrowserOwnerVerificationContract {
  @Autowired
  AccountVerificationService app;
  @Autowired
  AccountVerificationTransactions transactions;
  @Autowired
  AuthService auth;
  @Autowired
  AuthenticatedSessionResolver resolver;
  @Autowired
  UserAccountRepository users;
  @Autowired
  AuthSessionRepository sessions;
  @Autowired
  SessionRevocationTransactions revocations;
  @Autowired
  PasswordChangeTransactions replacements;
  @Autowired
  VaultService vault;
  @Autowired
  VaultItemRepository items;
  @Autowired
  JdbcTemplate jdbc;
  @Autowired
  PlatformTransactionManager manager;
  @MockitoSpyBean
  VerificationStore store;
  @MockitoSpyBean
  PasswordHashingService passwords;
  @MockitoSpyBean
  Clock clock;
  @MockitoSpyBean
  dev.keynest.seal.PasswordHasher hasher;
  @MockitoBean
  VerificationMail mail;
  AuthService.AuthResponse bearer;
  AuthenticatedSession browser;
  String password;
  private String cookieCredential;

  @BeforeEach
  void isolatedOwnerAndCookieAuthority() {
    for (String table : new String[]{"browser_csrf_sessions", "browser_csrf_bootstraps", "browser_csrf_admissions",
      "browser_csrf_clients", "verification_delivery_jobs", "verification_challenges", "verification_admissions",
      "verification_client_events", "verification_recipients", "verification_clients", "expiry_notification_outbox",
      "vault_items", "auth_sessions", "users"})
      jdbc.update("DELETE FROM " + table);
    when(mail.readiness()).thenReturn(VerificationMail.Readiness.READY);
    password = "old"; // Existing-owner proof remains eligible with a short legacy password.
    bearer = legacy("legacy-" + UUID.randomUUID() + "@example.invalid");
    cookieCredential = UUID.randomUUID().toString();
    String digest = SessionTokenDigest.digest(cookieCredential);
    sessions.saveAndFlush(AuthSession.browserCookie(UUID.randomUUID(), bearer.userId(), digest,
      clock.instant().plusSeconds(600), clock.instant()));
    browser = resolver.resolve(digest, SessionTransport.BROWSER_COOKIE).orElseThrow();
  }

  @Test
  void requestAndConfirmationPreservePasswordsVaultAndOtherSessionsWithoutIssuingAuthority() {
    var other = legacy("other-" + UUID.randomUUID() + "@example.invalid");
    var owner = users.findById(browser.ownerId()).orElseThrow();
    String hash = owner.getPasswordHash();
    var item = vault.create(owner,
      new VaultService.CreateVaultItemRequest("disposable", null, null, null, true, null, 30, 14));
    byte[] envelope = items.findById(item.id()).orElseThrow().getEnvelopeBytes().clone();
    String secret = vault.reveal(owner, item.id()).password();
    doAnswer(call -> {
      assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
      return call.callRealMethod();
    }).when(passwords).verifyAndClear(any(), any(), any());
    char[] current = password.toCharArray();
    assertThat(app.requestOwnerBrowser(browser, current, "client-owner"))
      .isEqualTo(VerificationStore.Admission.ACCEPTED);
    assertThat(cleared(current)).isTrue();
    try (Link link = claim()) {
      assertThat(link.delivery.request().owner().equals(binding())).isTrue();
      char[] token = link.copy();
      app.confirmOwnerBrowser(browser, token);
      assertThat(cleared(token)).isTrue();
      assertThat(status(() -> app.confirmOwnerBrowser(browser, link.copy()))).isEqualTo(400);
    }
    var verified = users.findById(browser.ownerId()).orElseThrow();
    assertThat(verified.isEmailVerified() && verified.getPasswordHash().equals(hash)).isTrue();
    assertThat(Arrays.equals(envelope, items.findById(item.id()).orElseThrow().getEnvelopeBytes())).isTrue();
    assertThat(vault.reveal(verified, item.id()).password().equals(secret)).isTrue();
    assertThat(sessions.count()).isEqualTo(3);
    assertThat(auth.requireUser(bearer.token()).getId().equals(browser.ownerId())).isTrue();
    assertThat(auth.requireUser(other.token()).getId().equals(other.userId())).isTrue();
    assertThat(app.requestOwnerBrowser(browser, password.toCharArray(), "client-owner"))
      .isEqualTo(VerificationStore.Admission.INVALID_BINDING);
    verify(mail, never()).send(any(), any());
  }

  @Test
  void malformedAndWrongPasswordsAreClearedWithoutAdmissionOrProofConsumption() {
    for (char[] input : new char[][]{null, new char[0], new char[32769]}) {
      assertThat(status(() -> app.requestOwnerBrowser(browser, input, "client-owner"))).isEqualTo(400);
      assertThat(input == null || cleared(input)).isTrue();
    }
    char[] wrong = UUID.randomUUID().toString().toCharArray();
    assertThat(status(() -> app.requestOwnerBrowser(browser, wrong, "client-owner"))).isEqualTo(403);
    assertThat(cleared(wrong)).isTrue();
    assertThat(count("verification_challenges")).isZero();
    request();
    try (Link link = claim()) {
      for (char[] token : new char[][]{null, new char[0], new char[44], "!".repeat(43).toCharArray()}) {
        assertThat(status(() -> app.confirmOwnerBrowser(browser, token))).isEqualTo(400);
        assertThat(token == null || cleared(token)).isTrue();
      }
      assertThat(usable(link)).isTrue();
    }
  }

  @Test
  void nullBearerForeignMissingAndExpiredSnapshotsCannotEnterTheCookieService() {
    var bearerSnapshot = resolver.resolve(SessionTokenDigest.digest(bearer.token()), SessionTransport.BEARER)
      .orElseThrow();
    for (AuthenticatedSession acting : new AuthenticatedSession[]{null, bearerSnapshot,
      new AuthenticatedSession(UUID.randomUUID(), browser.digest(), browser.expiresAt(),
        SessionTransport.BROWSER_COOKIE),
      new AuthenticatedSession(browser.ownerId(), SessionTokenDigest.digest(UUID.randomUUID().toString()),
        browser.expiresAt(), SessionTransport.BROWSER_COOKIE),
      new AuthenticatedSession(browser.ownerId(), browser.digest(), clock.instant(),
        SessionTransport.BROWSER_COOKIE)}) {
      char[] current = password.toCharArray(),
        token = UUID.randomUUID().toString().replace("-", "").concat("A".repeat(11)).toCharArray();
      assertThat(status(() -> app.requestOwnerBrowser(acting, current, "client-owner"))).isEqualTo(401);
      assertThat(status(() -> app.confirmOwnerBrowser(acting, token))).isEqualTo(401);
      assertThat(cleared(current) && cleared(token)).isTrue();
    }
    verify(passwords, never()).verifyAndClear(any(), any(), any());
    assertThat(count("verification_challenges")).isZero();
  }

  @Test
  void namespaceExpiryAndMissingAuthorityAreFreshBeforePasswordWork() {
    for (int change = 0; change < 3; change++) {
      int variant = change;
      mutate(variant);
      char[] current = password.toCharArray();
      assertThat(status(() -> app.requestOwnerBrowser(browser, current, "client-owner"))).isEqualTo(401);
      assertThat(cleared(current)).isTrue();
      restoreAuthority();
    }
    verify(passwords, never()).verifyAndClear(any(), any(), any());
  }

  @Test
  void postProofChangesFromEveryRevokingWriterRefuseToQueue() throws Exception {
    for (int change = 0; change < 5; change++) {
      var ready = new CountDownLatch(1);
      var release = new CountDownLatch(1);
      doAnswer(call -> {
        Object result = call.callRealMethod();
        ready.countDown();
        await(release);
        return result;
      }).when(passwords).verifyAndClear(any(), any(), any());
      try (var worker = Executors.newSingleThreadExecutor()) {
        char[] current = password.toCharArray();
        var pending = worker.submit(() -> status(() -> app.requestOwnerBrowser(browser, current, "client-owner")));
        try {
          await(ready);
          if (change < 3)
            mutate(change);
          else if (change == 3) {
            String hash = users.findById(browser.ownerId()).orElseThrow().getPasswordHash();
            revocations.revoke(bearer.userId(), hash, SessionTokenDigest.digest(bearer.token()));
          } else {
            String hash = users.findById(browser.ownerId()).orElseThrow().getPasswordHash();
            replacements.replace(bearer.userId(), hash, SessionTokenDigest.digest(bearer.token()), passwords
              .hash(dev.keynest.manager.security.PasswordHashingService.Work.startup(), UUID.randomUUID().toString()));
          }
        } finally {
          release.countDown();
        }
        assertThat(pending.get(15, TimeUnit.SECONDS)).isEqualTo(401);
        assertThat(cleared(current)).isTrue();
      } finally {
        release.countDown();
      }
      // Each variant gets a new isolated owner/session set; do not resurrect revoked authority.
      reset(passwords);
      isolatedOwnerAndCookieAuthority();
    }
    assertThat(count("verification_challenges")).isZero();
  }

  @Test
  void finalCheckRollsBackConsumedProofAndNamespaceExpiryDeletionOrAddressChanges() {
    for (int change = 0; change < 4; change++) {
      request();
      try (Link link = claim()) {
        int variant = change;
        doAnswer(call -> {
          Object result = call.callRealMethod();
          if (variant < 3)
            mutate(variant);
          else
            jdbc.update("UPDATE users SET email = ? WHERE id = ?", "changed-" + UUID.randomUUID() + "@example.invalid",
              browser.ownerId());
          return result;
        }).when(store).consume(any(), any(), any());
        char[] token = link.copy();
        assertThat(status(() -> app.confirmOwnerBrowser(browser, token))).isEqualTo(change == 3 ? 503 : 401);
        assertThat(cleared(token) && usable(link)).isTrue();
        assertThat(users.findById(browser.ownerId()).orElseThrow().isEmailVerified()).isFalse();
        doCallRealMethod().when(store).consume(any(), any(), any());
        app.confirmOwnerBrowser(browser, link.copy());
      }
      isolatedOwnerAndCookieAuthority();
    }
  }

  @Test
  void crossTransportReplayDoesNotConsumeEitherOriginalProof() {
    request();
    try (Link link = claim()) {
      jdbc.update("UPDATE auth_sessions SET transport_kind = 'BEARER' WHERE token_digest = ?", browser.digest());
      // Administrative fixture relabelling tests replay; production never converts session provenance.
      assertThat(status(() -> app.confirmOwner(cookieCredential, link.copy()))).isEqualTo(400);
      restoreAuthority();
      assertThat(usable(link)).isTrue();
      app.confirmOwnerBrowser(browser, link.copy());
    }
    isolatedOwnerAndCookieAuthority();
    app.requestOwner(bearer.token(), password.toCharArray(), "client-owner");
    try (Link link = claim()) {
      String digest = SessionTokenDigest.digest(bearer.token());
      jdbc.update("UPDATE auth_sessions SET transport_kind = 'BROWSER_COOKIE' WHERE token_digest = ?", digest);
      var relabelled = new AuthenticatedSession(bearer.userId(), digest, bearer.expiresAt(),
        SessionTransport.BROWSER_COOKIE);
      assertThat(status(() -> app.confirmOwnerBrowser(relabelled, link.copy()))).isEqualTo(400);
      jdbc.update("UPDATE auth_sessions SET transport_kind = 'BEARER' WHERE token_digest = ?", digest);
      app.confirmOwner(bearer.token(), link.copy());
    }
  }

  @Test
  void outageStopsRequestsButDoesNotStopAlreadyIssuedConfirmationOrLegacyAccess() {
    request();
    try (Link link = claim()) {
      when(mail.readiness()).thenReturn(VerificationMail.Readiness.UNCONFIGURED);
      char[] current = password.toCharArray();
      assertThat(status(() -> app.requestOwnerBrowser(browser, current, "client-owner"))).isEqualTo(503);
      assertThat(cleared(current) && !auth.requireUser(bearer.token()).isEmailVerified()).isTrue();
      app.confirmOwnerBrowser(browser, link.copy());
      assertThat(auth.requireUser(bearer.token()).isEmailVerified()).isTrue();
    }
  }

  @Test
  void unsupportedAddressStaysUnchangedAndDoesNotQueue() {
    String address = "é-" + UUID.randomUUID() + "@example.invalid";
    jdbc.update("UPDATE users SET email = ? WHERE id = ?", address, browser.ownerId());
    assertThat(status(() -> app.requestOwnerBrowser(browser, password.toCharArray(), "client-owner"))).isEqualTo(422);
    assertThat(users.findById(browser.ownerId()).orElseThrow().getEmail().equals(address)).isTrue();
    assertThat(count("verification_challenges")).isZero();
  }

  @Test
  void ambientAndIncompatibleTransactionContextsRefuseWithoutConsumingInputsOrProof() {
    request();
    try (Link link = claim()) {
      char[] current = password.toCharArray(), token = link.copy();
      committed().executeWithoutResult(tx -> {
        assertThat(status(() -> app.requestOwnerBrowser(browser, current, "client-owner"))).isEqualTo(503);
        assertThat(status(() -> app.confirmOwnerBrowser(browser, token))).isEqualTo(503);
      });
      assertThat(cleared(current) && cleared(token)).isTrue();
      for (boolean readOnly : new boolean[]{false, true}) {
        var stale = new TransactionTemplate(manager);
        stale.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        stale.setReadOnly(readOnly);
        char[] presented = link.copy();
        assertThat(
          status(() -> stale.executeWithoutResult(tx -> transactions.confirmOwnerForSession(binding(), presented))))
          .isEqualTo(503);
        assertThat(cleared(presented) && usable(link)).isTrue();
      }
      var stale = new TransactionTemplate(manager);
      stale.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
      String hash = users.findById(browser.ownerId()).orElseThrow().getPasswordHash();
      assertThat(status(
        () -> stale.executeWithoutResult(tx -> transactions.requestOwnerForSession(binding(), hash, "client-owner"))))
        .isEqualTo(503);
      assertThat(usable(link)).isTrue();
    }
  }

  @Test
  void independentConfirmationsHaveOneSuccessAndOneReplayRefusal() throws Exception {
    request();
    try (Link link = claim(); var pool = Executors.newFixedThreadPool(2)) {
      var start = new CountDownLatch(1);
      var first = pool.submit(() -> {
        await(start);
        return status(() -> app.confirmOwnerBrowser(browser, link.copy()));
      });
      var second = pool.submit(() -> {
        await(start);
        return status(() -> app.confirmOwnerBrowser(browser, link.copy()));
      });
      start.countDown();
      int one = first.get(15, TimeUnit.SECONDS), two = second.get(15, TimeUnit.SECONDS);
      assertThat((one == 204 && two == 400) || (one == 400 && two == 204)).isTrue();
    }
  }

  @Test
  void revocationAndConfirmationRespectTheSameOwnerLockOrder() throws Exception {
    for (boolean confirmationFirst : new boolean[]{false, true}) {
      request();
      try (Link link = claim(); var pool = Executors.newFixedThreadPool(2)) {
        var locked = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        String hash = users.findById(browser.ownerId()).orElseThrow().getPasswordHash();
        var holder = pool.submit(() -> committed().executeWithoutResult(tx -> {
          users.findForPolicyUpdate(browser.ownerId()).orElseThrow();
          if (confirmationFirst)
            transactions.confirmOwnerForSession(binding(), link.copy());
          else
            revocations.revoke(browser.ownerId(), hash, SessionTokenDigest.digest(bearer.token()));
          locked.countDown();
          await(release);
        }));
        try {
          await(locked);
          // Retained bearer work uses normal installation isolation even with this typed-path stress pool.
          var other = pool.submit(() -> confirmationFirst
            ? status(() -> committed().executeWithoutResult(
              tx -> revocations.revoke(browser.ownerId(), hash, SessionTokenDigest.digest(bearer.token()))))
            : status(() -> app.confirmOwnerBrowser(browser, link.copy())));
          release.countDown();
          holder.get(15, TimeUnit.SECONDS);
          assertThat(other.get(15, TimeUnit.SECONDS)).isEqualTo(confirmationFirst ? 204 : 401);
          assertThat(users.findById(browser.ownerId()).orElseThrow().isEmailVerified()).isEqualTo(confirmationFirst);
        } finally {
          release.countDown();
        }
      }
      isolatedOwnerAndCookieAuthority();
    }
  }

  @Test
  void rejectedResendKeepsProofAndAcceptedGenerationInvalidatesTheOldOne() {
    request();
    try (Link old = claim()) {
      assertThat(app.requestOwnerBrowser(browser, password.toCharArray(), "client-owner"))
        .isEqualTo(VerificationStore.Admission.RECIPIENT_LIMIT);
      assertThat(usable(old)).isTrue();
      doReturn(clock.instant().plusSeconds(61)).when(clock).instant();
      request();
      assertThat(usable(old)).isFalse();
      try (Link next = claim()) {
        app.confirmOwnerBrowser(browser, next.copy());
      }
    }
  }

  @Test
  void consumedProofRollsBackOnPrivateStoreFailureAndTheInputIsCleared() {
    request();
    try (Link link = claim()) {
      doAnswer(call -> {
        call.callRealMethod();
        throw new IllegalStateException(UUID.randomUUID().toString());
      }).when(store).consume(any(), any(), any());
      char[] token = link.copy();
      boolean fixed = false;
      try {
        app.confirmOwnerBrowser(browser, token);
      } catch (ResponseStatusException failure) {
        fixed = failure.getStatusCode().value() == 503 && failure.getCause() == null
          && "verification unavailable".equals(failure.getReason());
      }
      assertThat(fixed && cleared(token) && usable(link)).isTrue();
      assertThat(users.findById(browser.ownerId()).orElseThrow().isEmailVerified()).isFalse();
    }
  }

  @Test
  void typedRequestsUseTheSameGlobalPasswordWorkBudgetAsOtherOperations() throws Exception {
    var entered = new CountDownLatch(4);
    var release = new CountDownLatch(1);
    doAnswer(call -> {
      entered.countDown();
      await(release);
      return false;
    }).when(hasher).verifyPassword(any(), any());
    try (var pool = Executors.newFixedThreadPool(4)) {
      var occupied = new java.util.ArrayList<java.util.concurrent.Future<Boolean>>();
      for (int index = 0; index < 4; index++)
        occupied
          .add(pool.submit(() -> passwords.verify(dev.keynest.manager.security.PasswordHashingService.Work.startup(),
            UUID.randomUUID().toString(), "synthetic-hash")));
      char[] current = password.toCharArray();
      try {
        await(entered);
        assertThat(status(() -> app.requestOwnerBrowser(browser, current, "client-owner"))).isEqualTo(503);
        assertThat(cleared(current)).isTrue();
        assertThat(count("verification_challenges")).isZero();
      } finally {
        release.countDown();
      }
      for (var worker : occupied)
        assertThat(worker.get(15, TimeUnit.SECONDS)).isFalse();
    } finally {
      release.countDown();
    }
    doCallRealMethod().when(hasher).verifyPassword(any(), any());
    request();
  }

  @Test
  void anotherLiveCookieSessionAndOwnerCannotConsumeTheInitiatingSessionsProof() {
    request();
    try (Link link = claim()) {
      var other = legacy("other-" + UUID.randomUUID() + "@example.invalid");
      for (UUID owner : new UUID[]{browser.ownerId(), other.userId()}) {
        String digest = SessionTokenDigest.digest(UUID.randomUUID().toString());
        sessions.saveAndFlush(AuthSession.browserCookie(UUID.randomUUID(), owner, digest,
          clock.instant().plusSeconds(600), clock.instant()));
        var different = resolver.resolve(digest, SessionTransport.BROWSER_COOKIE).orElseThrow();
        char[] token = link.copy();
        assertThat(status(() -> app.confirmOwnerBrowser(different, token))).isEqualTo(400);
        assertThat(cleared(token) && usable(link)).isTrue();
      }
      app.confirmOwnerBrowser(browser, link.copy());
    }
  }

  @Test
  void databaseEligibilityConstraintRemainsAndUnverifiedLegacyOwnersKeepAccess() {
    boolean refused = false;
    try {
      jdbc.update("UPDATE users SET legacy_access_granted = FALSE WHERE id = ?", browser.ownerId());
    } catch (org.springframework.dao.DataIntegrityViolationException expected) {
      refused = true;
    }
    assertThat(refused).isTrue();
    assertThat(!auth.requireUser(bearer.token()).isEmailVerified()).isTrue();
    request();
  }

  @Test
  void failureAfterCommittedConfirmationDoesNotReplayOrUndoMailboxOwnership() {
    request();
    try (Link link = claim()) {
      var uncertain = mock(AccountVerificationTransactions.class);
      doAnswer(call -> {
        transactions.confirmOwnerForSession(call.getArgument(0), call.getArgument(1));
        throw new IllegalStateException(UUID.randomUUID().toString());
      }).when(uncertain).confirmOwnerForSession(any(), any());
      var service = new AccountVerificationService(auth, passwords, uncertain, store, mail,
        mock(OwnerSessionProof.class), clock);
      char[] token = link.copy();
      assertThat(status(() -> service.confirmOwnerBrowser(browser, token))).isEqualTo(503);
      assertThat(cleared(token) && !usable(link)).isTrue();
      assertThat(users.findById(browser.ownerId()).orElseThrow().isEmailVerified()).isTrue();
      assertThat(sessions.count()).isEqualTo(2);
      verify(uncertain).confirmOwnerForSession(any(), any());
    }
  }

  void request() {
    assertThat(app.requestOwnerBrowser(browser, password.toCharArray(), "client-owner"))
      .isEqualTo(VerificationStore.Admission.ACCEPTED);
  }
  AuthService.AuthResponse legacy(String email) {
    UUID id = UUID.randomUUID();
    jdbc.update("INSERT INTO users (id,email,password_hash,created_at,legacy_access_granted) VALUES (?,?,?,?,TRUE)", id,
      email, passwords.hash(dev.keynest.manager.security.PasswordHashingService.Work.startup(), password),
      clock.instant().atOffset(ZoneOffset.UTC));
    return committed().execute(tx -> auth.login(email, password));
  }
  TransactionTemplate committed() {
    var transaction = new TransactionTemplate(manager);
    transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    return transaction;
  }
  void mutate(int variant) {
    committed().executeWithoutResult(tx -> {
      users.findForPolicyUpdate(browser.ownerId()).orElseThrow();
      if (variant == 0)
        jdbc.update("UPDATE auth_sessions SET transport_kind = 'BEARER' WHERE token_digest = ?", browser.digest());
      else if (variant == 1)
        jdbc.update("UPDATE auth_sessions SET expires_at = ? WHERE token_digest = ?",
          clock.instant().minusSeconds(1).atOffset(ZoneOffset.UTC), browser.digest());
      else
        jdbc.update("DELETE FROM auth_sessions WHERE token_digest = ?", browser.digest());
    });
  }
  void restoreAuthority() {
    jdbc.update("UPDATE auth_sessions SET transport_kind = 'BROWSER_COOKIE', expires_at = ? WHERE token_digest = ?",
      browser.expiresAt().atOffset(ZoneOffset.UTC), browser.digest());
    jdbc.update("UPDATE users SET legacy_access_granted = TRUE WHERE id = ?", browser.ownerId());
  }
  OwnerBinding binding() {
    return new OwnerBinding(browser.ownerId(), browser.digest(), SessionTransport.BROWSER_COOKIE);
  }
  boolean usable(Link link) {
    return store.canConsume(link.copy(), Purpose.EXISTING_OWNER, binding());
  }
  Link claim() {
    return new Link(store.claimNext().orElseThrow());
  }
  long count(String table) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Long.class);
  }
  static int status(Runnable action) {
    try {
      action.run();
      return 204;
    } catch (ResponseStatusException failure) {
      return failure.getStatusCode().value();
    }
  }
  static boolean cleared(char[] value) {
    return value != null && Arrays.equals(value, new char[value.length]);
  }
  static void await(CountDownLatch latch) {
    try {
      if (!latch.await(10, TimeUnit.SECONDS))
        throw new IllegalStateException("Coordination timed out");
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Coordination interrupted");
    }
  }
  static final class Link implements AutoCloseable {
    final VerificationDelivery delivery;
    private final char[] token;
    Link(VerificationDelivery delivery) {
      this.delivery = delivery;
      var copy = new AtomicReference<char[]>();
      delivery.useToken(value -> copy.set(value.clone()));
      token = copy.get();
    }
    char[] copy() {
      return token.clone();
    }
    public void close() {
      Arrays.fill(token, '\0');
      delivery.close();
    }
    public String toString() {
      return "Link[redacted]";
    }
  }
}
