package dev.keynest.manager.run;

import dev.keynest.manager.auth.AuthenticatedSession;
import dev.keynest.manager.auth.OwnerSessionProof;
import dev.keynest.manager.auth.SessionTransport;
import dev.keynest.manager.auth.UserAccount;
import dev.keynest.manager.auth.UserAccountRepository;
import dev.keynest.manager.auth.secondfactor.SecondFactorService;
import dev.keynest.manager.config.RunTokenProperties;
import dev.keynest.manager.keyring.VaultKeys;
import dev.keynest.manager.runtoken.RunTokenDetails;
import dev.keynest.manager.runtoken.RunTokens;
import dev.keynest.manager.security.PasswordHashingService;
import dev.keynest.manager.vault.VaultRunItems;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import static dev.keynest.manager.run.RunTokenFailure.Code.*;

/**
 * An owner's run tokens as they make, see and end them (ADR-0043 §5). Making one needs a browser session, the account
 * password and, with two-step sign-in on, a code or a passkey for this one token: a token outlives the session that made
 * it, so a stolen session alone must not be enough. Listing and revoking need only the session.
 */
@Service
public class RunTokenService {
  /** How long a token can last, in days. */
  public static final Set<Integer> LIFETIMES = Set.of(1, 7, 30, 90);

  private final RunTokenProperties properties;
  private final RunTokens tokens;
  private final VaultRunItems items;
  private final VaultKeys keys;
  private final OwnerSessionProof proof;
  private final SecondFactorService secondFactors;
  private final UserAccountRepository users;
  private final EntityManager em;
  private final TransactionTemplate transaction;

  RunTokenService(RunTokenProperties properties, RunTokens tokens, VaultRunItems items, VaultKeys keys,
    OwnerSessionProof proof, SecondFactorService secondFactors, UserAccountRepository users, EntityManager em,
    PlatformTransactionManager transactions) {
    this.properties = properties;
    this.tokens = tokens;
    this.items = items;
    this.keys = keys;
    this.proof = proof;
    this.secondFactors = secondFactors;
    this.users = users;
    this.em = em;
    transaction = new TransactionTemplate(transactions);
    transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    transaction.setTimeout(30);
  }

  /** Whether tokens can be made and used here. */
  public boolean offered() {
    return properties.isEnabled();
  }

  public List<RunTokens.Listed> list(UUID owner) {
    try {
      return tokens.list(owner);
    } catch (RuntimeException unavailable) {
      throw new RunTokenFailure(RUN_TOKEN_FAILED);
    }
  }

  /** Ends one token, whatever the switch says. */
  public void revoke(UUID owner, UUID tokenId) {
    boolean ended;
    try {
      ended = tokens.revoke(owner, tokenId);
    } catch (RuntimeException unavailable) {
      throw new RunTokenFailure(RUN_TOKEN_FAILED);
    }
    if (!ended)
      throw new RunTokenFailure(RUN_TOKEN_MISSING);
  }

  /**
   * Makes a token for {@code days}. {@code answer} holds one code or passkey with two-step sign-in on, and nothing with
   * it off. The password is cleared on every exit.
   */
  public RunTokens.Issued create(AuthenticatedSession session, char[] password, SecondFactorService.Proof answer,
    RunTokenDetails details, int days) {
    // Whether an answer counted below has to be taken back: not after a wrong one, nor after a right one cleared them.
    boolean takeBack = false;
    try {
      requireMayMake(session);
      if (!LIFETIMES.contains(days) || answer.recoveryCode() != null
        || answer.code() != null && answer.passkey() != null)
        throw new RunTokenFailure(RUN_TOKEN_INVALID_REQUEST);
      boolean answered = answer.code() != null || answer.passkey() != null;
      boolean twoStep = secondFactors.active(session.ownerId());
      if (twoStep && !answered)
        throw new RunTokenFailure(RUN_TOKEN_CODE_REQUIRED);
      if (!twoStep && answered)
        throw new RunTokenFailure(RUN_TOKEN_INVALID_REQUEST);
      if (twoStep && !secondFactors.reserveAiKeyAnswer(session.ownerId()))
        throw new RunTokenFailure(RUN_TOKEN_CONFIRMATION_CLOSED);
      takeBack = twoStep;
      String verified;
      try {
        verified = proof.verify(session, password, hash -> hash);
      } catch (ResponseStatusException refused) {
        if (refused.getStatusCode().value() == 429)
          throw RunTokenFailure.limited(refused.getHeaders().getFirst("Retry-After"));
        RunTokenFailure.Code code = passwordRefusal(refused);
        if (code == RUN_TOKEN_PASSWORD_INCORRECT)
          takeBack = false;
        throw new RunTokenFailure(code);
      }
      Made made = transaction.execute(status -> make(session, verified, twoStep, answer, details, days));
      if (made == null)
        throw new RunTokenFailure(RUN_TOKEN_FAILED);
      if (made.issued() == null) {
        if (made.verdict() == SecondFactorService.AiKeyVerdict.WRONG)
          takeBack = false;
        throw new RunTokenFailure(refusal(made.verdict(), answer));
      }
      takeBack = false;
      return made.issued();
    } catch (RunTokenFailure refused) {
      throw refused;
    } catch (RuntimeException unavailable) {
      // Never log the cause: it may name envelope, session or SQL details.
      throw new RunTokenFailure(RUN_TOKEN_FAILED);
    } finally {
      if (password != null)
        Arrays.fill(password, '\0');
      if (takeBack)
        release(session.ownerId());
    }
  }

  /** The token, or the verdict that refused it after which a spent passkey challenge still commits. */
  private record Made(RunTokens.Issued issued, SecondFactorService.AiKeyVerdict verdict) {
    @Override
    public String toString() {
      return "MadeRunToken[redacted]";
    }
  }

  private void requireMayMake(AuthenticatedSession session) {
    if (!offered())
      throw new RunTokenFailure(RUN_TOKENS_DISABLED);
    if (session == null || session.transport() != SessionTransport.BROWSER_COOKIE)
      throw new RunTokenFailure(RUN_TOKEN_SESSION_REQUIRED);
    if (keys.keyringEnabled() && !keys.dataKeyWrites())
      throw new RunTokenFailure(RUN_TOKEN_CUSTODY_NOT_READY);
    if (keys.writesUnderDemoKey())
      throw new RunTokenFailure(RUN_TOKEN_DEMO_KEY);
  }

  /** Under the owner lock: the session and password again, the items, the limit, then the code or passkey. */
  private Made make(AuthenticatedSession session, String verified, boolean twoStep, SecondFactorService.Proof answer,
    RunTokenDetails details, int days) {
    UUID owner = session.ownerId();
    UserAccount account = users.findForPolicyUpdate(owner)
      .orElseThrow(() -> new RunTokenFailure(RUN_TOKEN_SESSION_ENDED));
    em.refresh(account, LockModeType.PESSIMISTIC_WRITE);
    if (!proof.current(session, verified))
      throw new RunTokenFailure(RUN_TOKEN_SESSION_ENDED);
    Set<UUID> refused = items.refused(owner, details.itemIds());
    if (!refused.isEmpty())
      throw new RunTokenFailure(RUN_TOKEN_ITEMS_REFUSED,
        details.itemIds().stream().filter(refused::contains).map(UUID::toString).toList());
    if (tokens.full(owner))
      throw new RunTokenFailure(RUN_TOKEN_LIMIT);
    if (twoStep) {
      SecondFactorService.AiKeyVerdict verdict = secondFactors.proveForRunToken(account, session.digest(), answer);
      if (!verdict.accepted())
        return new Made(null, verdict);
    } else if (secondFactors.requiredFor(owner))
      // Turned on since it was read above; the owner answers again with a code.
      throw new RunTokenFailure(RUN_TOKEN_CODE_REQUIRED);
    return new Made(tokens.issue(owner, details, days), null);
  }

  private static RunTokenFailure.Code passwordRefusal(ResponseStatusException refused) {
    if (PasswordHashingService.isBusy(refused))
      return RUN_TOKEN_PASSWORD_BUSY;
    return switch (refused.getStatusCode().value()) {
      case 400 -> RUN_TOKEN_INVALID_REQUEST;
      case 401 -> RUN_TOKEN_SESSION_ENDED;
      case 403 -> RUN_TOKEN_PASSWORD_INCORRECT;
      default -> RUN_TOKEN_FAILED;
    };
  }

  private static RunTokenFailure.Code refusal(SecondFactorService.AiKeyVerdict verdict,
    SecondFactorService.Proof answer) {
    return switch (verdict) {
      case WRONG -> answer.passkey() == null ? RUN_TOKEN_CODE_INCORRECT : RUN_TOKEN_PASSKEY_INCORRECT;
      case ALREADY_USED -> RUN_TOKEN_CODE_ALREADY_USED;
      case PASSKEY_REQUIRED -> RUN_TOKEN_PASSKEY_REQUIRED;
      // Turned off since it was read above: the answer no longer proves anything.
      case NOT_ON -> RUN_TOKEN_INVALID_REQUEST;
      case CODE, PASSKEY -> RUN_TOKEN_FAILED;
    };
  }

  private void release(UUID owner) {
    try {
      secondFactors.releaseAiKeyAnswer(owner);
    } catch (RuntimeException unavailable) {
      // The answer stays counted, which is the safe side; a right code or passkey clears it.
    }
  }
}
