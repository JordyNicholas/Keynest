package dev.keynest.manager.auth;

import dev.keynest.manager.auth.secondfactor.SecondFactorService;
import dev.keynest.manager.auth.secondfactor.SecondFactorService.Verdict;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.util.Locale;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

/**
 * The code step of a bearer sign-in (ADR-0029). The challenge names the owner; the owner's email selects the same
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

  SecondFactorSignIn(SecondFactorService secondFactors, UserAccountRepository users, AuthSessionRepository sessions,
    LoginAttemptLimiter loginAttempts, EntityManager em, PlatformTransactionManager transactions) {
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

  /** Exactly one of {@code code} and {@code recoveryCode} is non-null; the controller checks the shape first. */
  public Completed complete(String challenge, String code, String recoveryCode, String client) {
    if (TransactionSynchronizationManager.isActualTransactionActive())
      throw new IllegalStateException("The code step commits on its own");
    if ((code == null) == (recoveryCode == null))
      throw refused();
    byte[] digest = SecondFactorService.challengeDigest(challenge).orElseThrow(SecondFactorSignIn::refused);
    UUID ownerId = secondFactors.challengeOwner(digest).orElseThrow(SecondFactorSignIn::refused);
    String email = users.findById(ownerId).map(UserAccount::getEmail).orElseThrow(SecondFactorSignIn::refused);
    try (var attempt = loginAttempts.begin(email.trim().toLowerCase(Locale.ROOT), client)) {
      Step step;
      try {
        step = transaction.execute(status -> {
          UserAccount owner = users.findForPolicyUpdate(ownerId).orElse(null);
          if (owner == null)
            return new Step(Verdict.REFUSED, null);
          em.refresh(owner, LockModeType.PESSIMISTIC_WRITE);
          if (!owner.isActivationEligible())
            return new Step(Verdict.REFUSED, null);
          Verdict verdict = secondFactors.verifyChallenge(digest, owner, SessionTransport.BEARER, code, recoveryCode);
          boolean accepted = verdict == Verdict.ACCEPTED || verdict == Verdict.ACCEPTED_RECOVERY;
          return new Step(verdict, accepted ? AuthSessionIssuer.issue(owner, sessions) : null);
        });
      } catch (ResponseStatusException refusal) {
        throw refusal;
      } catch (RuntimeException failure) {
        // A secret that does not open or a database failure: the same 503 as the account routes, the attempt aborted.
        throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "second factor unavailable");
      }
      switch (step.verdict()) {
        case ACCEPTED, ACCEPTED_RECOVERY -> {
          attempt.succeeded();
          return new Completed(step.session(), step.verdict() == Verdict.ACCEPTED_RECOVERY);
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

  private record Step(Verdict verdict, AuthService.AuthResponse session) {
  }

  private static ResponseStatusException refused() {
    return new ResponseStatusException(HttpStatus.UNAUTHORIZED, "invalid credentials");
  }
}
