package dev.keynest.manager.auth;

import dev.keynest.manager.auth.csrf.BrowserCsrfState;
import dev.keynest.manager.auth.secondfactor.SecondFactorService;
import dev.keynest.manager.helper.HelperEndings;
import dev.keynest.manager.runtoken.RunTokens;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.function.Function;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Internal issuance/replacement only. Caller already verifies ingress, transport CSRF and bounded password proof. */
@Service
public final class BrowserSessionTransactions {
  private final UserAccountRepository users;
  private final AuthSessionRepository sessions;
  private final EntityManager em;
  private final BrowserCsrfState csrf;
  private final Clock clock;
  private final TransactionTemplate transactions;
  private final OwnerSessionProof proof;
  private final SecondFactorService secondFactors;
  private final BrowserSessionLimits limits;
  private final RunTokens runTokens;
  private final HelperEndings helpers;
  /** The bootstrap's lifetime (BrowserLifecycleFilter), and that of a second-factor challenge (ADR-0029 §3). */
  static final int BOOTSTRAP_SECONDS = 300;

  /** With the default browser session limits (30 minutes idle, 12 hours in all). */
  public BrowserSessionTransactions(UserAccountRepository users, AuthSessionRepository sessions, EntityManager em,
    BrowserCsrfState csrf, Clock clock, PlatformTransactionManager manager, OwnerSessionProof proof,
    SecondFactorService secondFactors, RunTokens runTokens, HelperEndings helpers) {
    this(users, sessions, em, csrf, clock, manager, proof, secondFactors, runTokens, helpers,
      new BrowserSessionLimits(java.time.Duration.ofMinutes(30), java.time.Duration.ofHours(12)));
  }

  @org.springframework.beans.factory.annotation.Autowired
  public BrowserSessionTransactions(UserAccountRepository users, AuthSessionRepository sessions, EntityManager em,
    BrowserCsrfState csrf, Clock clock, PlatformTransactionManager manager, OwnerSessionProof proof,
    SecondFactorService secondFactors, RunTokens runTokens, HelperEndings helpers, BrowserSessionLimits limits) {
    this.helpers = java.util.Objects.requireNonNull(helpers, "helpers");
    this.runTokens = java.util.Objects.requireNonNull(runTokens, "runTokens");
    this.limits = java.util.Objects.requireNonNull(limits, "limits");
    this.secondFactors = java.util.Objects.requireNonNull(secondFactors, "secondFactors");
    this.users = users;
    this.sessions = sessions;
    this.em = em;
    this.csrf = csrf;
    this.clock = clock;
    this.proof = proof;
    transactions = new TransactionTemplate(manager);
    transactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    transactions.setTimeout(10);
  }

  /** Trusted verified hash snapshot and a lazy maintained-framework nonce generator, never request-body authority. */
  public Optional<BrowserSessionGrant> issue(UUID ownerId, String verifiedHash, String bootstrapDigest,
    Supplier<char[]> generateNonce) {
    if (ownerId == null || verifiedHash == null || verifiedHash.isEmpty() || verifiedHash.length() > 255
      || bootstrapDigest == null || !bootstrapDigest.matches("[0-9a-f]{64}") || generateNonce == null)
      throw new IllegalArgumentException("Invalid browser issuance input");
    var challenge = new AtomicReference<SecondFactorService.IssuedChallenge>();
    var issued = committed(pending -> {
      var owner = users.findForPolicyUpdate(ownerId).orElse(null);
      if (owner == null)
        return Optional.empty();
      em.refresh(owner, LockModeType.PESSIMISTIC_WRITE);
      if (!owner.isActivationEligible() || !verifiedHash.equals(owner.getPasswordHash()))
        return Optional.empty();
      // ADR-0029: with the second factor on, the password alone issues no cookie. A browser challenge is issued
      // instead and the bootstrap stays, so the code step can finish this sign-in with the same CSRF binding.
      if (secondFactors.requiredFor(ownerId)) {
        // The bootstrap is renewed for the challenge's whole lifetime first: one issued earlier (by discovery or a
        // wrong password) would otherwise end the code step before the challenge does.
        if (!csrf.extendBootstrap(ownerId, bootstrapDigest, clock.instant().plusSeconds(BOOTSTRAP_SECONDS)))
          return Optional.empty();
        challenge.set(secondFactors.issueChallenge(ownerId, SessionTransport.BROWSER_COOKIE, verifiedHash));
        return Optional.empty();
      }
      if (!csrf.consumeBootstrap(ownerId, bootstrapDigest))
        return Optional.empty();
      sessions.reopenAgentApproval(ownerId);
      return Optional.of(create(ownerId, generateNonce, pending));
    });
    if (challenge.get() != null)
      throw new SecondFactorRequired(challenge.get());
    return issued;
  }

  /**
   * The password was right and the account needs its second factor (ADR-0029): the browser gets the committed
   * challenge, not a session. The sign-in attempt ends without a verdict: it neither counts as a failure nor clears
   * earlier ones. The challenge is never part of the message or {@link #toString()}.
   */
  public static final class SecondFactorRequired extends RuntimeException {
    private static final long serialVersionUID = 1L;
    private final transient SecondFactorService.IssuedChallenge challenge;
    private SecondFactorRequired(SecondFactorService.IssuedChallenge challenge) {
      super("second factor required", null, false, false);
      this.challenge = challenge;
    }

    public SecondFactorService.IssuedChallenge challenge() {
      return challenge;
    }

    /** How long the renewed bootstrap cookie lives: the same five minutes as the challenge. */
    public int bootstrapSeconds() {
      return BOOTSTRAP_SECONDS;
    }
  }

  /** The outcome of a browser code step: the verdict, and the session when the code was right. */
  public record CodeStep(SecondFactorService.Verdict verdict, Optional<BrowserSessionGrant> grant) {
    @Override
    public String toString() {
      return "BrowserCodeStep[" + verdict + "]";
    }
  }

  /**
   * The browser code step (ADR-0029 §3): under the owner lock, re-checks eligibility, verifies the challenge for the
   * browser transport, and only when the code is right consumes the sign-in bootstrap and issues the cookie session in
   * the same transaction. A wrong code commits its spent attempt and leaves the bootstrap for the next try.
   */
  public CodeStep completeSecondFactor(UUID ownerId, byte[] challengeDigest, SecondFactorService.Proof proof,
    String bootstrapDigest, Supplier<char[]> generateNonce) {
    if (ownerId == null || challengeDigest == null || proof == null || bootstrapDigest == null
      || !bootstrapDigest.matches("[0-9a-f]{64}") || generateNonce == null)
      throw new IllegalArgumentException("Invalid browser code step input");
    var verdict = new AtomicReference<>(SecondFactorService.Verdict.REFUSED);
    var issued = committed(pending -> {
      var owner = users.findForPolicyUpdate(ownerId).orElse(null);
      if (owner == null)
        return Optional.empty();
      em.refresh(owner, LockModeType.PESSIMISTIC_WRITE);
      if (!owner.isActivationEligible())
        return Optional.empty();
      var result = secondFactors.verifyChallenge(challengeDigest, owner, SessionTransport.BROWSER_COOKIE, proof);
      verdict.set(result);
      if (result != SecondFactorService.Verdict.ACCEPTED && result != SecondFactorService.Verdict.ACCEPTED_RECOVERY
        && result != SecondFactorService.Verdict.ACCEPTED_PASSKEY)
        return Optional.empty();
      // The bootstrap went away since the code step was admitted: roll the spent challenge back, refuse generically.
      if (!csrf.consumeBootstrap(ownerId, bootstrapDigest))
        throw new BootstrapSpent();
      sessions.reopenAgentApproval(ownerId);
      return Optional.of(create(ownerId, generateNonce, pending));
    });
    return new CodeStep(verdict.get(), issued);
  }

  /** Rolls back an accepted code step whose bootstrap is gone; answered as the generic refusal, not unavailable. */
  public static final class BootstrapSpent extends RuntimeException {
    private static final long serialVersionUID = 1L;
    private BootstrapSpent() {
      super("browser sign-in bootstrap gone", null, false, false);
    }
  }

  /** Trusted current-password proof and precomputed replacement hash; never converts bearer authority. */
  public Optional<BrowserSessionGrant> replacePassword(AuthenticatedSession acting, String verifiedHash, String newHash,
    Supplier<char[]> generateNonce) {
    if (acting == null || acting.transport() != SessionTransport.BROWSER_COOKIE || verifiedHash == null
      || verifiedHash.isEmpty() || verifiedHash.length() > 255 || newHash == null || newHash.isEmpty()
      || newHash.length() > 255 || generateNonce == null)
      throw new IllegalArgumentException("Invalid browser replacement input");
    return committed(pending -> {
      var owner = users.findForPolicyUpdate(acting.ownerId()).orElse(null);
      if (owner == null)
        return Optional.empty();
      em.refresh(owner, LockModeType.PESSIMISTIC_WRITE);
      if (!owner.isActivationEligible() || !verifiedHash.equals(owner.getPasswordHash())
        || !proof.current(acting, verifiedHash))
        return Optional.empty();
      owner.replacePasswordHash(newHash);
      sessions.deleteForOwner(acting.ownerId());
      sessions.deleteSecondFactorChallenges(acting.ownerId());
      // ADR-0043 §5: a password change also ends the owner's run tokens.
      runTokens.endAll(acting.ownerId());
      // ADR-0047 §7: and their helpers and every permission to ask for a run.
      helpers.endAll(acting.ownerId());
      sessions.endAgentConnections(acting.ownerId(), clock.instant());
      em.flush();
      return Optional.of(create(acting.ownerId(), generateNonce, pending));
    });
  }

  /** The outcome of a saved-key confirmation: the verdict, and the session that replaces this one when it was right. */
  public record AiKeyConfirmed(SecondFactorService.AiKeyVerdict verdict, Optional<BrowserSessionGrant> grant) {
    @Override
    public String toString() {
      return "AiKeyConfirmed[" + verdict + "]";
    }
  }

  /**
   * ADR-0041 §5: a right authenticator code or passkey confirms a browser session for the owner's saved AI provider keys
   * and replaces it, so a copy of the cookie taken earlier stops working. The start time stays, so the total lifetime
   * doesn't restart, and the counted reveals move to the new session. {@code passwordProven} says that the caller just
   * checked the account password, which also allows saving a key. A wrong answer commits only a spent passkey challenge;
   * the caller has counted the answer. Empty when this session or its credential is no longer current.
   */
  public Optional<AiKeyConfirmed> confirmAiKeys(AuthenticatedSession acting, String verifiedHash,
    SecondFactorService.Proof answer, boolean passwordProven, AiKeyConfirmations confirmations,
    Supplier<char[]> generateNonce) {
    if (acting == null || acting.transport() != SessionTransport.BROWSER_COOKIE || verifiedHash == null
      || answer == null || confirmations == null || generateNonce == null)
      throw new IllegalArgumentException("Invalid saved-key confirmation input");
    var verdict = new AtomicReference<SecondFactorService.AiKeyVerdict>();
    var grant = committed(pending -> {
      UUID ownerId = acting.ownerId();
      var owner = users.findForPolicyUpdate(ownerId).orElse(null);
      if (owner == null)
        return Optional.empty();
      em.refresh(owner, LockModeType.PESSIMISTIC_WRITE);
      if (!owner.isActivationEligible() || !verifiedHash.equals(owner.getPasswordHash())
        || !proof.current(acting, verifiedHash))
        return Optional.empty();
      // The row lock a reveal takes, so no reveal is counted on the old session while its count moves.
      var started = confirmations.lockSession(acting);
      if (started.isEmpty())
        return Optional.empty();
      verdict.set(secondFactors.proveForAiKeys(owner, acting.digest(), answer, passwordProven));
      if (!verdict.get().accepted())
        return Optional.empty();
      var next = create(ownerId, generateNonce, pending, started.orElseThrow());
      confirmations.confirm(acting, next.binding().digest(), passwordProven);
      sessions.deleteBrowserByTokenDigest(acting.digest());
      return Optional.of(next);
    });
    return verdict.get() == null ? Optional.empty() : Optional.of(new AiKeyConfirmed(verdict.get(), grant));
  }

  private BrowserSessionGrant create(UUID ownerId, Supplier<char[]> generateNonce,
    AtomicReference<BrowserSessionGrant> pending) {
    return create(ownerId, generateNonce, pending, clock.instant().truncatedTo(ChronoUnit.SECONDS));
  }

  /** {@code created} is now, or the start of the session that this one replaces. */
  private BrowserSessionGrant create(UUID ownerId, Supplier<char[]> generateNonce,
    AtomicReference<BrowserSessionGrant> pending, Instant created) {
    // ADR-0033 §2: a new browser session starts with the idle limit, capped by the total lifetime.
    var now = clock.instant().truncatedTo(ChronoUnit.SECONDS);
    var grant = BrowserSessionGrant.create(ownerId, clock, limits.expiry(created, now));
    pending.set(grant);
    var binding = grant.binding();
    sessions.saveAndFlush(
      AuthSession.browserCookie(UUID.randomUUID(), ownerId, binding.digest(), binding.expiresAt(), created));
    char[] expected = null;
    try {
      expected = generateNonce.get();
      csrf.bindSession(ownerId, binding.digest(), expected);
    } finally {
      if (expected != null)
        Arrays.fill(expected, '\0');
    }
    return grant;
  }

  private Optional<BrowserSessionGrant> committed(
    Function<AtomicReference<BrowserSessionGrant>, Optional<BrowserSessionGrant>> operation) {
    // A returned grant must follow its actual commit, never merely a nested callback in an ambient transaction.
    if (TransactionSynchronizationManager.isActualTransactionActive())
      throw new IllegalStateException("Browser issuance requires an independent transaction");
    var pending = new AtomicReference<BrowserSessionGrant>();
    boolean delivered = false;
    try {
      Optional<BrowserSessionGrant> result = transactions.execute(status -> {
        try {
          return operation.apply(pending);
        } catch (BootstrapSpent spent) {
          if (pending.get() != null)
            pending.get().close();
          throw spent;
        } catch (RuntimeException failure) {
          // Suppress all SQL/callback causes before framework rollback diagnostics.
          if (pending.get() != null)
            pending.get().close();
          throw new Unavailable();
        }
      });
      if (result == null || result.isEmpty())
        return Optional.empty();
      var grant = result.orElseThrow();
      grant.committed();
      grant.session(); // Refuse expiry during a slow/uncertain commit, without claiming the DB rolled back.
      delivered = true;
      return Optional.of(grant);
    } catch (BootstrapSpent spent) {
      throw spent;
    } catch (RuntimeException failure) {
      throw new Unavailable();
    } finally {
      if (!delivered && pending.get() != null)
        pending.get().close();
    }
  }

  public static final class Unavailable extends RuntimeException {
    private static final long serialVersionUID = 1L;
    private Unavailable() {
      super("Browser issuance unavailable");
    }
  }
}
