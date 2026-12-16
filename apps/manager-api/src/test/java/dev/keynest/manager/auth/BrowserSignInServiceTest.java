package dev.keynest.manager.auth;

import dev.keynest.manager.limits.LoginLimiterHarness;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.keynest.manager.config.LoginThrottleProperties;
import dev.keynest.manager.security.PasswordHashingService;
import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.server.ResponseStatusException;

class BrowserSignInServiceTest {
  @Test
  void normalizedKnownCredentialsUseTheSharedProofAndOnlyTheCommittedGrant() {
    var f = new Fixture(5);
    var work = new AtomicInteger();
    var bound = new AtomicInteger();
    when(f.passwords.verify(any(), anyString(), anyString())).thenAnswer(call -> {
      work.incrementAndGet();
      return "stored-hash".equals(call.getArgument(2));
    });
    try (var grant = grant(f.owner.getId())) {
      when(f.transactions.issue(any(), anyString(), anyString(), any())).thenAnswer(call -> {
        if (f.owner.getId().equals(call.getArgument(0)) && "stored-hash".equals(call.getArgument(1))
          && f.digest.equals(call.getArgument(2)))
          bound.incrementAndGet();
        return Optional.of(grant);
      });
      var issued = f.browser.signIn(" " + f.email.toUpperCase(java.util.Locale.ROOT) + " ", "synthetic candidate",
        f.digest, () -> new char[0]);
      assertThat(issued == grant && work.get() == 1 && bound.get() == 1).isTrue();
    }
  }

  @Test
  void aMatchingDummyStillCannotIssueForAMissingAccount() {
    var f = new Fixture(5);
    var work = new AtomicInteger();
    when(f.passwords.verify(any(), anyString(), anyString())).thenAnswer(call -> {
      if ("prepared-dummy".equals(call.getArgument(2)))
        work.incrementAndGet();
      return true;
    });
    assertThat(status(
      () -> f.browser.signIn("missing@example.invalid", "synthetic candidate", f.digest, () -> new char[0]), 401))
      .isTrue();
    assertThat(work.get() == 1 && noCalls(f.transactions)).isTrue();
  }

  @Test
  void normalizedFailureAdmissionIsSharedInBothDirections() {
    for (boolean bearerFirst : new boolean[]{false, true}) {
      var f = new Fixture(1);
      var work = new AtomicInteger();
      when(f.passwords.verify(any(), anyString(), anyString())).thenAnswer(call -> {
        work.incrementAndGet();
        return false;
      });
      Runnable bearer = () -> f.auth.login(f.email, "synthetic candidate");
      Runnable browser = () -> f.browser.signIn(" " + f.email.toUpperCase(java.util.Locale.ROOT) + " ",
        "synthetic candidate", f.digest, () -> new char[0]);
      assertThat(status(bearerFirst ? bearer : browser, 401)).isTrue();
      assertThat(status(bearerFirst ? browser : bearer, 429)).isTrue();
      assertThat(work.get() == 1 && noCalls(f.transactions)).isTrue();
    }
  }

  @Test
  void issuanceRefusalDoesNotFallBackToBearerIssuance() {
    var f = new Fixture(5);
    when(f.passwords.verify(any(), anyString(), anyString())).thenReturn(true);
    when(f.transactions.issue(any(), anyString(), anyString(), any())).thenReturn(Optional.empty());
    assertThat(status(() -> f.browser.signIn(f.email, "synthetic candidate", f.digest, () -> new char[0]), 401))
      .isTrue();
    assertThat(noCalls(f.sessions)).isTrue();
  }

  @Test
  void unexpectedFailureHasFixedStatusReasonAndNoCause() {
    var f = new Fixture(5);
    when(f.users.findByEmailIgnoreCase(anyString())).thenThrow(new IllegalStateException(UUID.randomUUID().toString()));
    boolean fixed = false;
    try {
      f.browser.signIn(f.email, "synthetic candidate", f.digest, () -> new char[0]);
    } catch (RuntimeException failure) {
      fixed = failure instanceof ResponseStatusException response && response.getStatusCode().value() == 503
        && "browser sign-in unavailable".equals(response.getReason()) && response.getCause() == null;
    }
    assertThat(fixed && noCalls(f.transactions)).isTrue();
  }

  @Test
  void ambientTransactionsRefuseBeforePasswordWork() {
    var f = new Fixture(5);
    boolean previous = TransactionSynchronizationManager.isActualTransactionActive();
    TransactionSynchronizationManager.setActualTransactionActive(true);
    try {
      boolean fixed = false;
      try {
        f.browser.signIn(f.email, "synthetic candidate", f.digest, () -> new char[0]);
      } catch (RuntimeException failure) {
        fixed = "Browser sign-in requires an independent context".equals(failure.getMessage());
      }
      assertThat(fixed && noCalls(f.transactions)).isTrue();
      assertThat(org.mockito.Mockito.mockingDetails(f.passwords).getInvocations().stream()
        .noneMatch(call -> call.getMethod().getName().equals("verify"))).isTrue();
    } finally {
      TransactionSynchronizationManager.setActualTransactionActive(previous);
    }
  }

  @Test
  void failedAdmissionCompletionClosesAnAlreadyIssuedGrant() {
    var shared = mock(AuthService.class);
    var transactions = mock(BrowserSessionTransactions.class);
    var browser = new BrowserSignInService(shared, transactions);
    try (var grant = grant(UUID.randomUUID())) {
      when(transactions.issue(any(), anyString(), anyString(), any())).thenReturn(Optional.of(grant));
      when(shared.withVerifiedSignIn(anyString(), anyString(), anyString(), any())).thenAnswer(call -> {
        java.util.function.BiFunction<UUID, String, BrowserSessionGrant> issue = call.getArgument(3);
        issue.apply(UUID.randomUUID(), "stored-hash");
        throw new IllegalStateException("private completion failure");
      });
      assertThat(status(() -> browser.signIn("account@example.invalid", "synthetic candidate",
        SessionTokenDigest.digest(UUID.randomUUID().toString()), () -> new char[0]), 503)).isTrue();
      boolean closed = false;
      try {
        grant.useCredential(value -> true);
      } catch (RuntimeException failure) {
        closed = "Browser session credential unavailable".equals(failure.getMessage());
      }
      assertThat(closed).isTrue();
    }
  }

  @Test
  void bearerPasswordWorkOccupiesTheSameGlobalBudgetAsBrowserWork() throws Exception {
    var users = mock(UserAccountRepository.class);
    var sessions = mock(AuthSessionRepository.class);
    var hasher = mock(dev.keynest.seal.PasswordHasher.class);
    when(hasher.hashPassword(any(char[].class))).thenReturn("prepared-dummy");
    var owner = dev.keynest.manager.testing.TestAccounts.account(UUID.randomUUID(), "budget@example.invalid",
      "stored-hash", Instant.now());
    when(users.findByEmailIgnoreCase(owner.getEmail())).thenReturn(Optional.of(owner));
    when(users.findForPolicyUpdate(owner.getId())).thenReturn(Optional.of(owner));
    var occupied = new java.util.concurrent.CountDownLatch(1);
    var release = new java.util.concurrent.CountDownLatch(1);
    when(hasher.verifyPassword(any(char[].class), anyString())).thenAnswer(call -> {
      occupied.countDown();
      if (!release.await(10, java.util.concurrent.TimeUnit.SECONDS))
        throw new IllegalStateException("Coordination timed out");
      return true;
    });
    var passwords = new PasswordHashingService(hasher, 1);
    var auth = new AuthService(users, sessions, passwords, LoginLimiterHarness.limiter(new LoginThrottleProperties()),
      mock(jakarta.persistence.EntityManager.class),
      org.mockito.Mockito.mock(dev.keynest.manager.auth.secondfactor.SecondFactorService.class));
    var issuance = mock(BrowserSessionTransactions.class);
    var browser = new BrowserSignInService(auth, issuance);
    try (var worker = java.util.concurrent.Executors.newSingleThreadExecutor()) {
      var bearer = worker.submit(() -> auth.login(owner.getEmail(), "synthetic candidate"));
      assertThat(occupied.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
      assertThat(status(() -> browser.signIn("missing@example.invalid", "synthetic candidate",
        SessionTokenDigest.digest(UUID.randomUUID().toString()), () -> new char[0]), 503)).isTrue();
      assertThat(noCalls(issuance)).isTrue();
      release.countDown();
      assertThat(bearer.get(10, java.util.concurrent.TimeUnit.SECONDS).userId().equals(owner.getId())).isTrue();
    } finally {
      release.countDown();
    }
  }

  private static BrowserSessionGrant grant(UUID owner) {
    var value = BrowserSessionGrant.create(owner, Clock.systemUTC());
    value.committed();
    return value;
  }
  private static boolean noCalls(Object dependency) {
    return org.mockito.Mockito.mockingDetails(dependency).getInvocations().isEmpty();
  }
  private static boolean status(Runnable work, int expected) {
    try {
      work.run();
      return false;
    } catch (RuntimeException failure) {
      return failure instanceof ResponseStatusException response && response.getStatusCode().value() == expected;
    }
  }
  private static class Fixture {
    final UserAccountRepository users = mock(UserAccountRepository.class);
    final AuthSessionRepository sessions = mock(AuthSessionRepository.class);
    final PasswordHashingService passwords = mock(PasswordHashingService.class);
    final BrowserSessionTransactions transactions = mock(BrowserSessionTransactions.class);
    final String email = "shared-" + UUID.randomUUID() + "@example.invalid";
    final UserAccount owner = dev.keynest.manager.testing.TestAccounts.account(UUID.randomUUID(), email, "stored-hash",
      Instant.now());
    final String digest = SessionTokenDigest.digest(UUID.randomUUID().toString());
    final AuthService auth;
    final BrowserSignInService browser;
    Fixture(int limit) {
      when(passwords.hash(any(), anyString())).thenReturn("prepared-dummy");
      when(users.findByEmailIgnoreCase(email)).thenReturn(Optional.of(owner));
      when(users.findForPolicyUpdate(owner.getId())).thenReturn(Optional.of(owner));
      var settings = new LoginThrottleProperties();
      settings.setFailureLimit(limit);
      auth = new AuthService(users, sessions, passwords, LoginLimiterHarness.limiter(settings),
        mock(jakarta.persistence.EntityManager.class),
        org.mockito.Mockito.mock(dev.keynest.manager.auth.secondfactor.SecondFactorService.class));
      browser = new BrowserSignInService(auth, transactions);
    }
  }
}
