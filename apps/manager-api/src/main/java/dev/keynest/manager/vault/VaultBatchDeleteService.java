package dev.keynest.manager.vault;

import dev.keynest.manager.auth.UserAccountRepository;
import jakarta.persistence.EntityManager;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import static dev.keynest.manager.vault.VaultBatchDeleteFailure.Code.*;

/**
 * Deletes several of one owner's Vault items at once (#468). All or nothing: when any requested id is not an item of
 * this owner (missing, already deleted or another account's), nothing is deleted and the answer does not say which.
 * HTTP supplies the transactional authorization guard; no agent capability is registered.
 */
@Service
public class VaultBatchDeleteService {
  /** Per-request cap, the same as the export selection cap. */
  public static final int MAX_ITEMS = 500;
  private final UserAccountRepository users;
  private final VaultItemRepository items;
  private final EntityManager em;
  private final TransactionTemplate transaction;

  public VaultBatchDeleteService(UserAccountRepository users, VaultItemRepository items, EntityManager em,
    PlatformTransactionManager transactions) {
    this.users = users;
    this.items = items;
    this.em = em;
    transaction = new TransactionTemplate(transactions);
    // Commit or rollback completes here, independent of any caller transaction.
    transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    transaction.setTimeout(30);
  }

  public Result delete(UUID owner, List<UUID> ids, Runnable authorizationCheck) {
    if (ids == null || ids.isEmpty() || new HashSet<>(ids).size() != ids.size())
      throw new VaultBatchDeleteFailure(DELETE_INVALID_REQUEST);
    if (ids.size() > MAX_ITEMS)
      throw new VaultBatchDeleteFailure(DELETE_LIMIT_EXCEEDED);
    try {
      // The fixed-field security event records the outcome; no item id or count is logged here.
      return transaction.execute(status -> {
        var account = users.findForPolicyUpdate(owner)
          .orElseThrow(() -> new VaultBatchDeleteFailure(DELETE_SESSION_REQUIRED));
        em.refresh(account);
        authorizationCheck.run();
        List<VaultItem> owned = items.findByUserIdAndIdIn(owner, ids);
        if (owned.size() != ids.size())
          throw new VaultBatchDeleteFailure(DELETE_SELECTION_UNAVAILABLE);
        // ADR-0031 §3 and ADR-0035 §5: links to a deleted login are cleared through the entity, so the anchor records it.
        for (VaultItem linked : items.findByUserIdAndForItemIn(owner, ids))
          if (!ids.contains(linked.getId()))
            linked.setForItem(null);
        items.deleteAll(owned);
        em.flush();
        authorizationCheck.run();
        return new Result(owned.size());
      });
    } catch (VaultBatchDeleteFailure expected) {
      throw expected;
    } catch (Exception ignored) {
      throw new VaultBatchDeleteFailure(DELETE_FAILED);
    }
  }

  public record Result(int deletedCount) {
  }
}
