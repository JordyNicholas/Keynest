package dev.keynest.manager.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import dev.keynest.manager.auth.verification.VerificationMail;
import dev.keynest.manager.auth.verification.VerificationStore;
import dev.keynest.manager.security.PasswordHashingService;
import java.time.Clock;
import java.time.Instant;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

class AccountVerificationServiceTest {
  private final AuthService auth = mock(AuthService.class);
  private final PasswordHashingService passwords = mock(PasswordHashingService.class);
  private final AccountVerificationTransactions transactions = mock(AccountVerificationTransactions.class);
  private final VerificationStore store = mock(VerificationStore.class);
  private final VerificationMail mail = mock(VerificationMail.class);
  private final OwnerSessionProof proof = mock(OwnerSessionProof.class);
  private final Clock clock = Clock.systemUTC();
  private final AccountVerificationService service = new AccountVerificationService(auth, passwords, transactions,
    store, mail, proof, clock);
  private final UserAccount owner = dev.keynest.manager.testing.TestAccounts.account(UUID.randomUUID(),
    "synthetic@example.invalid", "stored-hash", Instant.now());
  private final AuthenticatedSession browser = new AuthenticatedSession(owner.getId(),
    SessionTokenDigest.digest(UUID.randomUUID().toString()), Instant.now().plusSeconds(600),
    SessionTransport.BROWSER_COOKIE);

  private void ready() {
    when(mail.readiness()).thenReturn(VerificationMail.Readiness.READY);
    when(auth.requireUser(anyString())).thenReturn(owner);
    doReturn(true).when(passwords).verifyAndClear(any(), any(), anyString());
    doReturn("new-hash").when(passwords).hashAndClear(any(), any());
    when(store.canConsume(any(), any(), any())).thenReturn(true);
    when(transactions.requestOwner(any(), any(), any(), any())).thenReturn(VerificationStore.Admission.ACCEPTED);
    doReturn(VerificationStore.Admission.ACCEPTED).when(transactions).requestOwnerForSession(any(), any(), any());
    doAnswer(call -> {
      Function<String, Object> callback = call.getArgument(2);
      return callback.apply("stored-hash");
    }).when(proof).verify(any(), any(), any());
  }

  @Test
  void browserBearerAndActivationShareOneNonqueuedPasswordPermitInEveryDirection() throws Exception {
    for (int firstKind = 0; firstKind < 3; firstKind++) {
      for (int secondKind = 0; secondKind < 3; secondKind++) {
        ready();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        int activeKind = firstKind;
        doAnswer(call -> {
          if (activeKind == 0) {
            entered.countDown();
            await(release);
          }
          return true;
        }).when(passwords).verifyAndClear(any(), any(), anyString());
        doAnswer(call -> {
          if (activeKind == 1) {
            entered.countDown();
            await(release);
          }
          Function<String, Object> callback = call.getArgument(2);
          return callback.apply("stored-hash");
        }).when(proof).verify(any(), any(), any());
        doAnswer(call -> {
          if (activeKind == 2) {
            entered.countDown();
            await(release);
          }
          return "new-hash";
        }).when(passwords).hashAndClear(any(), any());
        try (var pool = Executors.newSingleThreadExecutor()) {
          var first = pool.submit(() -> operation(activeKind, privatePassword(), new char[43]));
          char[] candidate = privatePassword(), token = new char[43];
          try {
            await(entered);
            int competingKind = secondKind;
            assertThat(status(() -> operation(competingKind, candidate, token))).isEqualTo(429);
            assertThat(cleared(candidate) && (competingKind != 2 || cleared(token))).isTrue();
          } finally {
            release.countDown();
          }
          first.get(10, TimeUnit.SECONDS);
        } finally {
          release.countDown();
        }
        service.requestOwnerBrowser(browser, privatePassword(), "synthetic-client");
      }
    }
  }

  @Test
  void privateProofAndMutationFailuresAreFixedClearedAndReleaseAdmission() {
    ready();
    doThrow(new IllegalStateException(UUID.randomUUID().toString())).when(proof).verify(any(), any(), any());
    char[] first = privatePassword();
    assertFixed(() -> service.requestOwnerBrowser(browser, first, "synthetic-client"));
    assertThat(cleared(first)).isTrue();
    ready();
    doThrow(new IllegalStateException(UUID.randomUUID().toString())).when(transactions).requestOwnerForSession(any(),
      any(), any());
    char[] second = privatePassword();
    assertFixed(() -> service.requestOwnerBrowser(browser, second, "synthetic-client"));
    assertThat(cleared(second)).isTrue();
    ready();
    assertThat(service.requestOwnerBrowser(browser, privatePassword(), "synthetic-client"))
      .isEqualTo(VerificationStore.Admission.ACCEPTED);
  }

  @Test
  void confirmationClearsOnPrivateFailureAndRefusesMalformedOrBearerAuthority() {
    doThrow(new IllegalStateException(UUID.randomUUID().toString())).when(transactions).confirmOwnerForSession(any(),
      any());
    char[] token = new char[43];
    assertFixed(() -> service.confirmOwnerBrowser(browser, token));
    assertThat(cleared(token)).isTrue();
    var bearer = new AuthenticatedSession(browser.ownerId(), browser.digest(), browser.expiresAt(),
      SessionTransport.BEARER);
    char[] second = new char[43];
    assertThat(status(() -> service.confirmOwnerBrowser(bearer, second))).isEqualTo(401);
    assertThat(cleared(second)).isTrue();
    assertThat(status(() -> service.confirmOwnerBrowser(browser, null))).isEqualTo(400);
    verify(transactions).confirmOwnerForSession(any(), any());
    verifyNoInteractions(passwords, auth, proof, store, mail);
  }

  @Test
  void activationIsAnonymousWorkFromTheResolvedClientAndOwnerRequestsAreOwnerWork() {
    ready();
    service.activate("t".repeat(43).toCharArray(), privatePassword(), "203.0.113.9");
    var anonymous = org.mockito.ArgumentCaptor.forClass(PasswordHashingService.Work.class);
    verify(passwords).hashAndClear(anonymous.capture(), any());
    assertThat(anonymous.getValue().kind()).isEqualTo(PasswordHashingService.Kind.ANONYMOUS);
    assertThat(anonymous.getValue().clientBucket()).isEqualTo("203.0.113.9");
    service.requestOwner("Bearer synthetic", privatePassword(), "synthetic-client");
    var owned = org.mockito.ArgumentCaptor.forClass(PasswordHashingService.Work.class);
    verify(passwords).verifyAndClear(owned.capture(), any(), anyString());
    assertThat(owned.getValue().kind()).isEqualTo(PasswordHashingService.Kind.OWNER);
    assertThat(owned.getValue().ownerId()).isEqualTo(owner.getId());
  }

  private void operation(int kind, char[] password, char[] token) {
    if (kind == 0)
      service.requestOwner("Bearer synthetic", password, "synthetic-client");
    else if (kind == 1)
      service.requestOwnerBrowser(browser, password, "synthetic-client");
    else
      service.activate(token, password);
  }
  private static char[] privatePassword() {
    return UUID.randomUUID().toString().toCharArray();
  }
  private static boolean cleared(char[] input) {
    return Arrays.equals(input, new char[input.length]);
  }
  private static int status(Runnable action) {
    try {
      action.run();
      return 204;
    } catch (ResponseStatusException failure) {
      return failure.getStatusCode().value();
    }
  }
  private static void assertFixed(Runnable action) {
    boolean fixed = false;
    try {
      action.run();
    } catch (ResponseStatusException failure) {
      fixed = failure.getStatusCode().value() == 503 && "verification unavailable".equals(failure.getReason())
        && failure.getCause() == null;
    }
    assertThat(fixed).isTrue();
  }
  private static void await(CountDownLatch latch) throws InterruptedException {
    if (!latch.await(10, TimeUnit.SECONDS))
      throw new IllegalStateException("Coordination timed out");
  }
}
