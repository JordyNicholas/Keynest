package dev.keynest.manager.auth;

import dev.keynest.manager.auth.secondfactor.SecondFactorService;
import dev.keynest.manager.security.PasswordHashingService;
import java.util.Arrays;
import java.util.Optional;
import java.util.function.Supplier;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * ADR-0041 §5: confirms a browser session for the owner's saved AI provider keys with an authenticator code or a passkey,
 * and with the account password too when the owner is about to save one. Five wrong answers close it for the owner, in
 * every session, until a right code or passkey, here or at sign-in. Every answer is counted before it is checked and
 * taken back unless it was wrong, so answers sent at once share the same five.
 */
@Service
public class AiKeyConfirmationService {
  /** How a confirmation ended; everything but {@code CONFIRMED} leaves the session as it was. */
  public enum Outcome {
    CONFIRMED, WRONG_PASSWORD, WRONG_CODE, WRONG_PASSKEY, CODE_ALREADY_USED, PASSKEY_REQUIRED, CLOSED, SECOND_FACTOR_OFF, SESSION_REQUIRED, BUSY, LIMITED, UNAVAILABLE
  }

  /** The replacing session is set only when confirmed; the caller writes its cookie. */
  public record Result(Outcome outcome, Optional<BrowserSessionGrant> grant, String retryAfter) {
    private static Result of(Outcome outcome) {
      return new Result(outcome, Optional.empty(), null);
    }

    @Override
    public String toString() {
      return "AiKeyConfirmation[" + outcome + "]";
    }
  }

  private final OwnerSessionProof proof;
  private final SecondFactorService secondFactors;
  private final BrowserSessionTransactions sessions;
  private final AiKeyConfirmations confirmations;

  AiKeyConfirmationService(OwnerSessionProof proof, SecondFactorService secondFactors,
    BrowserSessionTransactions sessions, AiKeyConfirmations confirmations) {
    this.proof = proof;
    this.secondFactors = secondFactors;
    this.sessions = sessions;
    this.confirmations = confirmations;
  }

  /**
   * Exactly one of {@code code} and {@code passkey} is set, a code well formed; {@code password} is {@code null} when the
   * owner only wants to use a key. The password is cleared on every exit.
   */
  public Result confirm(AuthenticatedSession acting, char[] password, String code, String passkey,
    Supplier<char[]> generateNonce) {
    // Whether the answer counted below has to be taken back: not after a wrong one, nor after a right one cleared them.
    boolean takeBack = false;
    try {
      String current;
      try {
        current = proof.readCurrentHash(acting);
      } catch (ResponseStatusException gone) {
        return Result.of(Outcome.SESSION_REQUIRED);
      }
      if (!secondFactors.active(acting.ownerId()))
        return Result.of(Outcome.SECOND_FACTOR_OFF);
      if (!secondFactors.reserveAiKeyAnswer(acting.ownerId()))
        return Result.of(Outcome.CLOSED);
      takeBack = true;
      if (password != null) {
        try {
          current = proof.verify(acting, password, hash -> hash);
        } catch (ResponseStatusException refused) {
          int status = refused.getStatusCode().value();
          takeBack = status != 403;
          if (status == 429)
            return new Result(Outcome.LIMITED, Optional.empty(), refused.getHeaders().getFirst("Retry-After"));
          return Result.of(status == 403
            ? Outcome.WRONG_PASSWORD
            : PasswordHashingService.isBusy(refused)
              ? Outcome.BUSY
              : status == 401 ? Outcome.SESSION_REQUIRED : Outcome.UNAVAILABLE);
        }
      }
      var confirmed = sessions.confirmAiKeys(acting, current, new SecondFactorService.Proof(code, null, passkey),
        password != null, confirmations, generateNonce);
      if (confirmed.isEmpty())
        return Result.of(Outcome.SESSION_REQUIRED);
      return switch (confirmed.orElseThrow().verdict()) {
        case CODE, PASSKEY -> {
          takeBack = false;
          yield new Result(Outcome.CONFIRMED, confirmed.orElseThrow().grant(), null);
        }
        case WRONG -> {
          takeBack = false;
          yield Result.of(passkey == null ? Outcome.WRONG_CODE : Outcome.WRONG_PASSKEY);
        }
        case ALREADY_USED -> Result.of(Outcome.CODE_ALREADY_USED);
        case PASSKEY_REQUIRED -> Result.of(Outcome.PASSKEY_REQUIRED);
        case NOT_ON -> Result.of(Outcome.SECOND_FACTOR_OFF);
      };
    } catch (RuntimeException unavailable) {
      // No SQL, session or credential detail leaves this boundary.
      return Result.of(Outcome.UNAVAILABLE);
    } finally {
      if (password != null)
        Arrays.fill(password, '\0');
      if (takeBack)
        release(acting);
    }
  }

  private void release(AuthenticatedSession acting) {
    try {
      secondFactors.releaseAiKeyAnswer(acting.ownerId());
    } catch (RuntimeException unavailable) {
      // The answer stays counted, which is the safe side; a right code or passkey clears it.
    }
  }
}
