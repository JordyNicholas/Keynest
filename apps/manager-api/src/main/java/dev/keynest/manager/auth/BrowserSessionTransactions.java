package dev.keynest.manager.auth;

import dev.keynest.manager.auth.csrf.BrowserCsrfState;
import dev.keynest.manager.auth.secondfactor.SecondFactorService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import java.util.concurrent.atomic.AtomicBoolean;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.time.Clock;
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
  /** Absent only in unit harnesses that construct this without the second factor. */
  private final SecondFactorService secondFactors;

  /** Without the second factor: unit harnesses only. */
  public BrowserSessionTransactions(UserAccountRepository users, AuthSessionRepository sessions, EntityManager em,
    BrowserCsrfState csrf, Clock clock, PlatformTransactionManager manager, OwnerSessionProof proof) {
    this(users, sessions, em, csrf, clock, manager, proof, null);
  }

  @Autowired
  public BrowserSessionTransactions(UserAccountRepository users, AuthSessionRepository sessions, EntityManager em,
    BrowserCsrfState csrf, Clock clock, PlatformTransactionManager manager, OwnerSessionProof proof,
    SecondFactorService secondFactors) {
    this.secondFactors = secondFactors;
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
    var secondFactorRequired = new AtomicBoolean();
    var issued = committed(pending -> {
      var owner = users.findForPolicyUpdate(ownerId).orElse(null);
      if (owner == null)
        return Optional.empty();
      em.refresh(owner, LockModeType.PESSIMISTIC_WRITE);
      if (!owner.isActivationEligible() || !verifiedHash.equals(owner.getPasswordHash()))
        return Optional.empty();
      // ADR-0029 build step 1: browser sign-in cannot finish with a code yet, so an account with a second factor gets
      // no cookie from the password alone. Checked before the bootstrap is consumed, so nothing changes.
      if (secondFactors != null && secondFactors.requiredFor(ownerId)) {
        secondFactorRequired.set(true);
        return Optional.empty();
      }
      if (!csrf.consumeBootstrap(ownerId, bootstrapDigest))
        return Optional.empty();
      return Optional.of(create(ownerId, generateNonce, pending));
    });
    if (secondFactorRequired.get())
      throw new SecondFactorRequired();
    return issued;
  }

  /**
   * The password was right, but the account needs a second factor that browser sign-in cannot take yet. The sign-in
   * attempt ends without a verdict: it neither counts as a failure nor clears earlier ones.
   */
  public static final class SecondFactorRequired extends ResponseStatusException {
    private static final long serialVersionUID = 1L;
    private SecondFactorRequired() {
      super(HttpStatus.FORBIDDEN, "second factor required");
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
      em.flush();
      return Optional.of(create(acting.ownerId(), generateNonce, pending));
    });
  }

  private BrowserSessionGrant create(UUID ownerId, Supplier<char[]> generateNonce,
    AtomicReference<BrowserSessionGrant> pending) {
    var grant = BrowserSessionGrant.create(ownerId, clock);
    pending.set(grant);
    var binding = grant.binding();
    sessions.saveAndFlush(AuthSession.browserCookie(UUID.randomUUID(), ownerId, binding.digest(), binding.expiresAt(),
      binding.expiresAt().minus(7, ChronoUnit.DAYS)));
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
