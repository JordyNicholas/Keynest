package dev.keynest.manager.auth;

import dev.keynest.manager.auth.csrf.BrowserCsrfState;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.time.Clock;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Internal issuance only. Caller must already verify bounded password proof, bootstrap CSRF and ingress. */
@Service
public final class BrowserSessionTransactions {
  private final UserAccountRepository users;
  private final AuthSessionRepository sessions;
  private final EntityManager em;
  private final BrowserCsrfState csrf;
  private final Clock clock;
  private final TransactionTemplate transactions;

  public BrowserSessionTransactions(UserAccountRepository users, AuthSessionRepository sessions, EntityManager em,
    BrowserCsrfState csrf, Clock clock, PlatformTransactionManager manager) {
    this.users = users;
    this.sessions = sessions;
    this.em = em;
    this.csrf = csrf;
    this.clock = clock;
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
    // A returned grant must follow its actual commit, never merely a nested callback in an ambient transaction.
    if (TransactionSynchronizationManager.isActualTransactionActive())
      throw new IllegalStateException("Browser issuance requires an independent transaction");
    var pending = new AtomicReference<BrowserSessionGrant>();
    boolean delivered = false;
    try {
      Optional<BrowserSessionGrant> result = transactions.execute(status -> {
        try {
          var owner = users.findForPolicyUpdate(ownerId).orElse(null);
          if (owner == null)
            return Optional.empty();
          em.refresh(owner, LockModeType.PESSIMISTIC_WRITE);
          if (!owner.isActivationEligible() || !verifiedHash.equals(owner.getPasswordHash()))
            return Optional.empty();
          if (!csrf.consumeBootstrap(ownerId, bootstrapDigest))
            return Optional.empty();
          var grant = BrowserSessionGrant.create(ownerId, clock);
          pending.set(grant);
          var binding = grant.binding();
          sessions.saveAndFlush(AuthSession.browserCookie(UUID.randomUUID(), ownerId, binding.digest(),
            binding.expiresAt(), binding.expiresAt().minus(7, ChronoUnit.DAYS)));
          char[] expected = null;
          try {
            expected = generateNonce.get();
            csrf.bindSession(ownerId, binding.digest(), expected);
          } finally {
            if (expected != null)
              Arrays.fill(expected, '\0');
          }
          return Optional.of(grant);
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
