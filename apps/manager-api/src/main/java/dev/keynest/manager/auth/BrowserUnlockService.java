package dev.keynest.manager.auth;

import dev.keynest.manager.auth.secondfactor.SecondFactorFailure;
import dev.keynest.manager.auth.secondfactor.SecondFactorService;
import java.util.Arrays;
import org.springframework.stereotype.Service;

/**
 * ADR-0033 §2: the owner proves the account password again (and a code when two-step sign-in is on) to start the
 * browser session's reveal count over. The session must still be live and its credential unchanged, checked again
 * under the owner lock; nothing else changes.
 */
@Service
public class BrowserUnlockService {
  private final OwnerSessionProof proof;
  private final SecondFactorService secondFactors;
  private final RevealBudget budget;

  public BrowserUnlockService(OwnerSessionProof proof, SecondFactorService secondFactors, RevealBudget budget) {
    this.proof = proof;
    this.secondFactors = secondFactors;
    this.budget = budget;
  }

  /**
   * Consumes and clears the password on every exit. A wrong password is a 403 {@code ResponseStatusException}; a code,
   * recovery code or passkey problem a {@link SecondFactorFailure}; anything else is unavailable. Returns how the
   * second factor was proven, for the security event (ADR-0034 §7).
   */
  public SecondFactorService.Method unlock(AuthenticatedSession acting, char[] password, String code,
    String recoveryCode, String passkey) {
    try {
      if (acting == null || acting.transport() != SessionTransport.BROWSER_COOKIE)
        throw new IllegalArgumentException("Browser session required");
      var proof = new SecondFactorService.Proof(code, recoveryCode, passkey);
      var method = new java.util.concurrent.atomic.AtomicReference<SecondFactorService.Method>();
      // The proof turns any failure inside it into "unavailable", so a code refusal is carried out beside it.
      SecondFactorFailure refused = proof(acting, password, proof, method);
      if (refused != null)
        throw refused;
      return method.get();
    } finally {
      if (password != null)
        Arrays.fill(password, '\0');
    }
  }

  private SecondFactorFailure proof(AuthenticatedSession acting, char[] password, SecondFactorService.Proof proof,
    java.util.concurrent.atomic.AtomicReference<SecondFactorService.Method> method) {
    return this.proof.verify(acting, password, verified -> {
      try {
        method.set(secondFactors.proveForUnlock(acting.ownerId(), acting.digest(), proof, () -> {
          if (!this.proof.current(acting, verified))
            throw new SecondFactorFailure(SecondFactorFailure.Code.SECOND_FACTOR_SESSION_REQUIRED);
        }));
      } catch (SecondFactorFailure failure) {
        return failure;
      }
      budget.reset(acting);
      return null;
    });
  }
}
