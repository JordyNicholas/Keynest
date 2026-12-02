package dev.keynest.manager.auth;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import dev.keynest.manager.security.PasswordHashingService;
import java.time.Instant;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

class PasswordChangeServiceTest {
  private final AuthService auth = mock(AuthService.class);
  private final PasswordHashingService passwords = mock(PasswordHashingService.class);
  private final PasswordChangeTransactions transactions = mock(PasswordChangeTransactions.class);
  private final OwnerSessionProof proof = mock(OwnerSessionProof.class);
  private final BrowserSessionTransactions browser = mock(BrowserSessionTransactions.class);
  private final PasswordChangeService service = new PasswordChangeService(auth, passwords, transactions, proof,
    browser);
  private final UserAccount owner = dev.keynest.manager.testing.TestAccounts.account(UUID.randomUUID(),
    "synthetic@example.invalid", "stored-hash", Instant.now());
  private static final String NEXT = "Synthetic new password!42";

  @Test
  void verifiesLegacyCurrentProofBeforeHashingAndConsumesBothBuffers() {
    when(auth.requireUser("Bearer synthetic")).thenReturn(owner);
    when(passwords.verifyAndClear(any(), any(), eq("stored-hash"))).thenReturn(true);
    when(passwords.hashAndClear(any(), any())).thenReturn("new-hash");
    char[] current = "short".toCharArray(), next = NEXT.toCharArray();
    service.change("Bearer synthetic", current, next);
    assertThat(Arrays.equals(current, new char[current.length])).isTrue();
    assertThat(Arrays.equals(next, new char[next.length])).isTrue();
    var order = inOrder(passwords, transactions);
    order.verify(passwords).verifyAndClear(any(), any(), eq("stored-hash"));
    order.verify(passwords).hashAndClear(any(), any());
    order.verify(transactions).replace(owner.getId(), "stored-hash", SessionTokenDigest.digest("synthetic"),
      "new-hash");
  }

  @Test
  void invalidNewPasswordsAndAliasedBuffersCannotPerformPasswordWork() {
    for (String value : new String[]{"", " ".repeat(15), "🔑".repeat(14), "a".repeat(32769)}) {
      char[] current = "legacy".toCharArray(), next = value.toCharArray();
      status(() -> service.change("Bearer synthetic", current, next), HttpStatus.BAD_REQUEST);
      assertThat(Arrays.equals(current, new char[current.length])).isTrue();
      assertThat(Arrays.equals(next, new char[next.length])).isTrue();
    }
    char[] alias = NEXT.toCharArray();
    status(() -> service.change("Bearer synthetic", alias, alias), HttpStatus.BAD_REQUEST);
    verifyNoInteractions(auth, passwords, transactions);
  }

  @Test
  void wrongProofDoesNotHashTheReplacementOrMutate() {
    when(auth.requireUser("Bearer synthetic")).thenReturn(owner);
    char[] current = "wrong".toCharArray(), next = NEXT.toCharArray();
    status(() -> service.change("Bearer synthetic", current, next), HttpStatus.FORBIDDEN);
    assertThat(Arrays.equals(next, new char[next.length])).isTrue();
    verify(passwords, never()).hashAndClear(any(), any());
    verifyNoInteractions(transactions);
  }

  @Test
  void hashingFailureClearsBothBuffersAndReleasesAdmission() {
    when(auth.requireUser("Bearer synthetic")).thenReturn(owner);
    when(passwords.verifyAndClear(any(), any(), anyString())).thenReturn(true);
    when(passwords.hashAndClear(any(), any())).thenThrow(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE))
      .thenReturn("new-hash");
    char[] current = "legacy".toCharArray(), next = NEXT.toCharArray();
    status(() -> service.change("Bearer synthetic", current, next), HttpStatus.SERVICE_UNAVAILABLE);
    assertThat(Arrays.equals(current, new char[current.length])).isTrue();
    assertThat(Arrays.equals(next, new char[next.length])).isTrue();
    verifyNoInteractions(transactions);
    service.change("Bearer synthetic", "legacy".toCharArray(), NEXT.toCharArray());
    verify(transactions).replace(any(), anyString(), anyString(), eq("new-hash"));
  }

  @Test
  void simultaneousLocalRequestIsRejectedWithoutQueuingAndCleared() throws Exception {
    when(auth.requireUser("Bearer synthetic")).thenReturn(owner);
    var entered = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    when(passwords.verifyAndClear(any(), any(), anyString())).thenAnswer(call -> {
      entered.countDown();
      assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
      return true;
    });
    when(passwords.hashAndClear(any(), any())).thenReturn("new-hash");
    try (var pool = Executors.newSingleThreadExecutor()) {
      var first = pool.submit(() -> service.change("Bearer synthetic", "legacy".toCharArray(), NEXT.toCharArray()));
      try {
        assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
        char[] current = "legacy".toCharArray(), next = NEXT.toCharArray();
        status(() -> service.change("Bearer synthetic", current, next), HttpStatus.TOO_MANY_REQUESTS);
        assertThat(Arrays.equals(current, new char[current.length])).isTrue();
        assertThat(Arrays.equals(next, new char[next.length])).isTrue();
      } finally {
        release.countDown();
      }
      first.get(10, TimeUnit.SECONDS);
    }
    verify(passwords).verifyAndClear(any(), any(), anyString());
  }

  @Test
  void typedInvalidInputAndBearerAuthorityCannotHashOrIssue() {
    var acting = new AuthenticatedSession(owner.getId(), SessionTokenDigest.digest(UUID.randomUUID().toString()),
      Instant.now().plusSeconds(60), SessionTransport.BEARER);
    char[] current = "legacy".toCharArray(), next = NEXT.toCharArray();
    status(() -> service.changeBrowser(acting, current, next, () -> new char[0]), HttpStatus.UNAUTHORIZED);
    assertThat(cleared(current) && cleared(next)).isTrue();
    for (String value : new String[]{"", " ".repeat(15), "🔑".repeat(14), "x".repeat(32769)}) {
      char[] old = "legacy".toCharArray(), replacement = value.toCharArray();
      status(() -> service.changeBrowser(acting, old, replacement, () -> new char[0]), HttpStatus.BAD_REQUEST);
      assertThat(cleared(old) && cleared(replacement)).isTrue();
    }
    char[] alias = NEXT.toCharArray();
    status(() -> service.changeBrowser(acting, alias, alias, () -> new char[0]), HttpStatus.BAD_REQUEST);
    assertThat(cleared(alias) && noCalls(proof) && noCalls(passwords) && noCalls(browser)).isTrue();
  }

  @Test
  void bothDirectionsOfBearerAndBrowserWorkShareOneOperationPermit() throws Exception {
    var acting = new AuthenticatedSession(owner.getId(), SessionTokenDigest.digest(UUID.randomUUID().toString()),
      Instant.now().plusSeconds(60), SessionTransport.BROWSER_COOKIE);
    when(auth.requireUser("Bearer synthetic")).thenReturn(owner);
    when(passwords.hashAndClear(any(), any())).thenReturn("new-hash");
    for (boolean typedFirst : new boolean[]{false, true}) {
      var entered = new CountDownLatch(1);
      var release = new CountDownLatch(1);
      try (var committed = BrowserSessionGrant.create(owner.getId(), java.time.Clock.systemUTC())) {
        committed.committed();
        when(browser.replacePassword(any(), anyString(), anyString(), any()))
          .thenReturn(java.util.Optional.of(committed));
        doAnswer(call -> {
          if (!typedFirst) {
            entered.countDown();
            if (!release.await(10, TimeUnit.SECONDS))
              throw new IllegalStateException("Coordination timed out");
          }
          return true;
        }).when(passwords).verifyAndClear(any(), any(), anyString());
        doAnswer(call -> {
          if (typedFirst) {
            entered.countDown();
            if (!release.await(10, TimeUnit.SECONDS))
              throw new IllegalStateException("Coordination timed out");
          }
          java.util.function.Function<String, Object> callback = call.getArgument(2);
          return callback.apply("stored-hash");
        }).when(proof).verify(any(), any(), any());
        try (var pool = Executors.newSingleThreadExecutor()) {
          var first = pool.submit(() -> {
            if (typedFirst) {
              try (var grant = service.changeBrowser(acting, "legacy".toCharArray(), NEXT.toCharArray(),
                () -> new char[0])) {
                grant.session();
              }
            } else
              service.change("Bearer synthetic", "legacy".toCharArray(), NEXT.toCharArray());
          });
          try {
            assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
            char[] old = "legacy".toCharArray(), replacement = NEXT.toCharArray();
            status(() -> {
              if (typedFirst)
                service.change("Bearer synthetic", old, replacement);
              else
                service.changeBrowser(acting, old, replacement, () -> new char[0]);
            }, HttpStatus.TOO_MANY_REQUESTS);
            assertThat(cleared(old) && cleared(replacement)).isTrue();
          } finally {
            release.countDown();
          }
          first.get(10, TimeUnit.SECONDS);
        }
      }
    }
  }

  @Test
  void lateFailureAfterIssuanceClosesGrantAndSanitizesWithoutClaimingDatabaseRollback() {
    var acting = new AuthenticatedSession(owner.getId(), SessionTokenDigest.digest(UUID.randomUUID().toString()),
      Instant.now().plusSeconds(60), SessionTransport.BROWSER_COOKIE);
    try (var grant = BrowserSessionGrant.create(owner.getId(), java.time.Clock.systemUTC())) {
      grant.committed();
      when(passwords.hashAndClear(any(), any())).thenReturn("new-hash");
      when(browser.replacePassword(any(), anyString(), anyString(), any())).thenReturn(java.util.Optional.of(grant));
      doAnswer(call -> {
        java.util.function.Function<String, Object> callback = call.getArgument(2);
        callback.apply("stored-hash");
        throw new IllegalStateException(UUID.randomUUID().toString());
      }).when(proof).verify(any(), any(), any());
      char[] old = "legacy".toCharArray(), replacement = NEXT.toCharArray();
      boolean fixed = false;
      try {
        service.changeBrowser(acting, old, replacement, () -> new char[0]);
      } catch (ResponseStatusException failure) {
        fixed = failure.getStatusCode().value() == 503 && "password replacement unavailable".equals(failure.getReason())
          && failure.getCause() == null;
      }
      boolean closed = false;
      try {
        grant.useCredential(value -> true);
      } catch (RuntimeException failure) {
        closed = true;
      }
      assertThat(fixed && closed && cleared(old) && cleared(replacement)).isTrue();
    }
  }

  @Test
  void hashingReplacementUsesTheExistingGlobalPasswordWorkCapacity() throws Exception {
    var hasher = mock(dev.keynest.seal.PasswordHasher.class);
    var entered = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    when(hasher.hashPassword(any(char[].class))).thenAnswer(call -> {
      entered.countDown();
      if (!release.await(10, TimeUnit.SECONDS))
        throw new IllegalStateException("Coordination timed out");
      return "new-hash";
    });
    var budget = new PasswordHashingService(hasher, 1);
    var sharedProof = mock(OwnerSessionProof.class);
    doAnswer(call -> {
      java.util.function.Function<String, Object> callback = call.getArgument(2);
      return callback.apply("stored-hash");
    }).when(sharedProof).verify(any(), any(), any());
    var service = new PasswordChangeService(auth, budget, transactions, sharedProof, browser);
    var acting = new AuthenticatedSession(owner.getId(), SessionTokenDigest.digest(UUID.randomUUID().toString()),
      Instant.now().plusSeconds(60), SessionTransport.BROWSER_COOKIE);
    try (var pool = Executors.newSingleThreadExecutor()) {
      var occupied = pool
        .submit(() -> budget.hashAndClear(dev.keynest.manager.security.PasswordHashingService.Work.startup(),
          "synthetic other work".toCharArray()));
      try {
        assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
        char[] old = "legacy".toCharArray(), replacement = NEXT.toCharArray();
        status(() -> service.changeBrowser(acting, old, replacement, () -> new char[0]),
          HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(cleared(old) && cleared(replacement) && noCalls(browser) && noCalls(transactions)).isTrue();
      } finally {
        release.countDown();
      }
      assertThat("new-hash".equals(occupied.get(10, TimeUnit.SECONDS))).isTrue();
    }
  }

  private static boolean cleared(char[] value) {
    return Arrays.equals(value, new char[value.length]);
  }
  private static boolean noCalls(Object mock) {
    return org.mockito.Mockito.mockingDetails(mock).getInvocations().isEmpty();
  }

  private static void status(Runnable action, HttpStatus status) {
    assertThatThrownBy(action::run).isInstanceOfSatisfying(ResponseStatusException.class,
      failure -> assertThat(failure.getStatusCode()).isEqualTo(status));
  }
}
