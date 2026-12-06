package dev.keynest.manager.vault;

import dev.keynest.manager.auth.UserAccountRepository;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Migrates one vault row to Seal v2 with item AAD v1 (ADR-0024 §5) in its own transaction, under the same owner lock
 * as user edits. Idempotent: a row already on v2 and item AAD v1 is only recorded as such.
 */
@Service
public class VaultSealMigrator {
  /** Result of one row. */
  public enum Outcome {
    MIGRATED, ALREADY_CURRENT, GONE
  }

  private final VaultItemRepository items;
  private final UserAccountRepository users;
  private final VaultService vault;

  public VaultSealMigrator(VaultItemRepository items, UserAccountRepository users, VaultService vault) {
    this.items = items;
    this.users = users;
    this.vault = vault;
  }

  /**
   * Rewrites one row. Any failure (for example an envelope that does not open) rolls back this row only and is
   * thrown to the caller, which counts it without logging any envelope or secret content.
   */
  @Transactional
  public Outcome migrate(UUID itemId) {
    UUID owner = items.findOwnerIdById(itemId).orElse(null);
    if (owner == null || users.findForPolicyUpdate(owner).isEmpty())
      return Outcome.GONE;
    // Loaded after the owner lock, so a concurrent edit has either committed or waits for this row.
    VaultItem item = items.findById(itemId).orElse(null);
    if (item == null || !owner.equals(item.getUserId()))
      return Outcome.GONE;
    if (!VaultService.needsSealMigration(item)) {
      // Re-record whenever the stored value disagrees with the bytes (NULL, or left stale by a pre-V14 build or a
      // database writer), so the row leaves the pending set.
      if (!java.util.Objects.equals(item.getSealVersion(), VaultItem.sealVersionOf(item.getEnvelopeBytes())))
        item.setEnvelopeBytes(item.getEnvelopeBytes());
      return Outcome.ALREADY_CURRENT;
    }
    item.setEnvelopeBytes(vault.resealForMigration(item));
    item.setAadVersion(VaultItemAad.VERSION_ITEM_V1);
    return Outcome.MIGRATED;
  }
}
