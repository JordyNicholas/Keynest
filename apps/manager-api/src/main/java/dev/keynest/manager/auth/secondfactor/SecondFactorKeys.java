package dev.keynest.manager.auth.secondfactor;

import dev.keynest.manager.auth.UserAccountRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The keyring's view of the sealed second-factor secrets (ADR-0029 §4 with ADR-0026): a secret moves to its owner's
 * active data key when the keyring migration moves vault items, moves off a retiring data key with them, and keeps
 * that key from being deleted while it names it. Each move reseals under the owner lock in its own transaction and
 * bumps the row version, which is part of the secret's AAD. Nothing about a secret or an envelope is logged.
 */
@Component
public class SecondFactorKeys {
  private final SecondFactorStore store;
  private final SecondFactorSecrets secrets;
  private final UserAccountRepository users;
  private final EntityManager em;
  private final TransactionTemplate transaction;

  SecondFactorKeys(SecondFactorStore store, SecondFactorSecrets secrets, UserAccountRepository users, EntityManager em,
    PlatformTransactionManager transactions) {
    this.store = store;
    this.secrets = secrets;
    this.users = users;
    this.em = em;
    transaction = new TransactionTemplate(transactions);
    transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    transaction.setTimeout(30);
  }

  /** The data key the owner's secret names, if any; the caller holds the owner lock. */
  public Optional<String> dataKeyIdOf(UUID owner) {
    return store.find(owner).flatMap(factor -> SecondFactorSecrets.dataKeyIdOf(factor.sealedSecret()));
  }

  /** Secrets not yet under a per-user data key while writes use data keys: the migration's pending count. */
  public long pendingDataKeyMigration() {
    if (!secrets.dataKeyWrites())
      return 0;
    return store.ownersNotOnDataKey(Integer.MAX_VALUE).size();
  }

  /**
   * Moves up to {@code limit} secrets that are not under a data key to their owners' data keys; returns how many
   * moved. Does nothing unless writes use data keys. A secret that fails stays for a later pass.
   */
  public Moved migrateToDataKeys(int limit) {
    if (!secrets.dataKeyWrites())
      return new Moved(0, 0);
    int moved = 0;
    int failed = 0;
    // One row per account, so the candidates are read at once; each move then locks its owner.
    for (UUID owner : store.ownersNotOnDataKey(limit)) {
      try {
        if (reseal(owner, false))
          moved++;
      } catch (RuntimeException failure) {
        // Never log the cause: it may name envelope details. The secret stays for a later pass.
        failed++;
      }
    }
    return new Moved(moved, failed);
  }

  /** What a migration batch did with the secrets. */
  public record Moved(int moved, int failed) {
  }

  /** Moves the owner's secret off a retiring data key to the active one; false when there was nothing to move. */
  public boolean resealIfRetiring(UUID owner) {
    return reseal(owner, true);
  }

  private boolean reseal(UUID owner, boolean retiringOnly) {
    Boolean done = transaction.execute(status -> {
      var account = users.findForPolicyUpdate(owner).orElse(null);
      if (account == null)
        return false;
      em.refresh(account, LockModeType.PESSIMISTIC_WRITE);
      var factor = store.find(owner).orElse(null);
      if (factor == null)
        return false;
      boolean due = retiringOnly
        ? secrets.namesRetiringDataKey(owner, factor.sealedSecret())
        : SecondFactorSecrets.dataKeyIdOf(factor.sealedSecret()).isEmpty();
      if (!due)
        return false;
      byte[] secret = secrets.open(owner, factor.sealedSecret(), factor.rowVersion());
      try {
        long next = factor.rowVersion() + 1;
        return store.reseal(owner, factor.rowVersion(), secrets.seal(owner, secret, next), next);
      } finally {
        Arrays.fill(secret, (byte) 0);
      }
    });
    return Boolean.TRUE.equals(done);
  }
}
