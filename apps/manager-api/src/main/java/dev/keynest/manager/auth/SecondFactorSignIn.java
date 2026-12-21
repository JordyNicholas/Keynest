package dev.keynest.manager.auth;

import dev.keynest.manager.auth.secondfactor.SecondFactorService;
import dev.keynest.manager.auth.secondfactor.SecondFactorService.Verdict;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.Supplier;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

/**
 * The code step of a bearer or browser sign-in (ADR-0029). The challenge names the owner; the owner's email selects the same
 * shared sign-in budget as the password step, so a wrong code counts there as a failed sign-in. Every refusal is the
 * generic 401; a refused challenge that is not a guess (wrong route, password changed, expired) does not count.
 */
@Service
public class SecondFactorSignIn {
  private final SecondFactorService secondFactors;
  private final UserAccountRepository users;
  private final AuthSessionRepository sessions;
  private final LoginAttemptLimiter loginAttempts;
  private final EntityManager em;
  private final TransactionTemplate transaction;
  private final BrowserSessionTransactions browsers;

  SecondFactorSignIn(SecondFactorService secondFactors, UserAccountRepository users, AuthSessionRepository sessions,
    LoginAttemptLimiter loginAttempts, EntityManager em, PlatformTransactionManager transactions,
    BrowserSessionTransactions browsers) {
    this.browsers = browsers;
    this.secondFactors = secondFactors;
    this.users = users;
    this.sessions = sessions;
    this.loginAttempts = loginAttempts;
    this.em = em;
    transaction = new TransactionTemplate(transactions);
    transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    transaction.setTimeout(10);
  }

  /** A session from a sign-in that finished with a code; {@code recoveryCodeUsed} feeds the security event. */
  public record Completed(AuthService.AuthResponse session, boolean recoveryCodeUsed) {
  }

  /**
   * Exactly one of {@code code} and {@code recoveryCode} is non-null; the controller checks the shape first. The bearer
   * route never takes a passkey (ADR-0034 §2).
   */
  public Completed complete(String challenge, String code, String recoveryCode, String client) {
    var proof = new SecondFactorService.Proof(code, recoveryCode, null);
    var session = run(challenge, proof, client, (digest, ownerId) -> {
      try {
        return transaction.execute(status -> {
          UserAccount owner = users.findForPolicyUpdate(ownerId).orElse(null);
          if (owner == null)
            return new Step<AuthService.AuthResponse>(Verdict.REFUSED, null);
          em.refresh(owner, LockModeType.PESSIMISTIC_WRITE);
          if (!owner.isActivationEligible())
            return new Step<AuthService.AuthResponse>(Verdict.REFUSED, null);
          Verdict verdict = secondFactors.verifyChallenge(digest, owner, SessionTransport.BEARER, proof);
          return new Step<>(verdict, accepted(verdict) ? AuthSessionIssuer.issue(owner, sessions) : null);
        });
      } catch (ResponseStatusException refusal) {
        throw refusal;
      } catch (RuntimeException failure) {
        // A secret that does not open or a database failure: the same 503 as the account routes, the attempt aborted.
        throw unavailable();
      }
    });
    return new Completed(session.value(), session.verdict() == Verdict.ACCEPTED_RECOVERY);
  }

  /** A browser session from a sign-in that finished with a code; the caller writes the cookie. */
  public record BrowserCompleted(BrowserSessionGrant grant, SecondFactorService.Method method) {
    public boolean recoveryCodeUsed() {
      return method == SecondFactorService.Method.RECOVERY_CODE;
    }

    @Override
    public String toString() {
      return "BrowserCompleted[redacted]";
    }
  }

  /**
   * The browser code step (ADR-0029 §3): the same challenge checks and budget as the bearer step, on the browser
   * transport, finishing with the sign-in bootstrap the browser already holds. Admission and bootstrap CSRF precede it.
   */
  public BrowserCompleted completeBrowser(String challenge, SecondFactorService.Proof proof, String client,
    String bootstrapDigest, Supplier<char[]> nonce) {
    if (bootstrapDigest == null || nonce == null)
      throw new IllegalArgumentException("Invalid browser code step context");
    var issued = new AtomicReference<BrowserSessionGrant>();
    boolean handedOff = false;
    try {
      var session = run(challenge, proof, client, (digest, ownerId) -> {
        try {
          var step = browsers.completeSecondFactor(ownerId, digest, proof, bootstrapDigest, nonce);
          step.grant().ifPresent(issued::set);
          return new Step<>(step.verdict(), step.grant().orElse(null));
        } catch (BrowserSessionTransactions.BootstrapSpent spent) {
          // Rolled back, challenge kept: the browser starts again from its bootstrap. Not a guess.
          return new Step<BrowserSessionGrant>(Verdict.REFUSED, null);
        } catch (RuntimeException failure) {
          throw unavailable();
        }
      });
      var completed = new BrowserCompleted(session.value(), method(session.verdict()));
      handedOff = true;
      return completed;
    } finally {
      // A session that committed but cannot be handed to the browser (the budget failed after it) is wiped here.
      if (!handedOff && issued.get() != null)
        issued.get().close();
    }
  }

  /**
   * Shared checks and budget of both code steps: the challenge names the owner, and the owner's email selects the
   * shared sign-in budget, so a wrong code counts as a failed sign-in.
   */
  private <T> Step<T> run(String challenge, SecondFactorService.Proof proof, String client,
    BiFunction<byte[], UUID, Step<T>> verify) {
    if (TransactionSynchronizationManager.isActualTransactionActive())
      throw new IllegalStateException("The code step commits on its own");
    if (proof.code() == null && proof.recoveryCode() == null && proof.passkey() == null
      || (proof.code() != null ? 1 : 0) + (proof.recoveryCode() != null ? 1 : 0)
        + (proof.passkey() != null ? 1 : 0) != 1)
      throw refused();
    byte[] digest = SecondFactorService.challengeDigest(challenge).orElseThrow(SecondFactorSignIn::refused);
    UUID ownerId = secondFactors.challengeOwner(digest).orElseThrow(SecondFactorSignIn::refused);
    String email = users.findById(ownerId).map(UserAccount::getEmail).orElseThrow(SecondFactorSignIn::refused);
    try (var attempt = loginAttempts.begin(email.trim().toLowerCase(Locale.ROOT), client)) {
      Step<T> step = verify.apply(digest, ownerId);
      switch (step.verdict()) {
        case ACCEPTED, ACCEPTED_RECOVERY, ACCEPTED_PASSKEY -> {
          attempt.succeeded();
          return step;
        }
        case WRONG_CODE -> {
          // The spent attempt committed above; the budget counts the guess after it.
          attempt.failed();
          throw refused();
        }
        default -> throw refused();
      }
    }
  }

  private static boolean accepted(Verdict verdict) {
    return verdict == Verdict.ACCEPTED || verdict == Verdict.ACCEPTED_RECOVERY || verdict == Verdict.ACCEPTED_PASSKEY;
  }

  private static SecondFactorService.Method method(Verdict verdict) {
    return switch (verdict) {
      case ACCEPTED_RECOVERY -> SecondFactorService.Method.RECOVERY_CODE;
      case ACCEPTED_PASSKEY -> SecondFactorService.Method.PASSKEY;
      default -> SecondFactorService.Method.CODE;
    };
  }

  private static ResponseStatusException unavailable() {
    return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "second factor unavailable");
  }

  private record Step<T>(Verdict verdict, T value) {
  }

  private static ResponseStatusException refused() {
    return new ResponseStatusException(HttpStatus.UNAUTHORIZED, "invalid credentials");
  }
}
