package dev.keynest.manager.vault;

import dev.keynest.manager.auth.UserAccountRepository;
import dev.keynest.manager.keyring.VaultKeys;
import java.util.Objects;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Migrates one vault row to Seal v2 with item AAD v1 (ADR-0024 §5), and with data key writes to the owner's data key
 * (ADR-0026 §4), in its own transaction, under the same owner lock as user edits. One target per row, never
 * downgraded. Idempotent: a row already on its target is only recorded as such.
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
    if (!vault.needsMigration(item)) {
      // Re-record whenever a stored value disagrees with the bytes (NULL, or left stale by an older build or a
      // database writer), so the row leaves the pending set.
      byte[] envelope = item.getEnvelopeBytes();
      if (!Objects.equals(item.getSealVersion(), VaultItem.sealVersionOf(envelope))
        || !Objects.equals(item.getDataKeySealed(), VaultKeys.namesDataKey(envelope)))
        item.setEnvelopeBytes(envelope);
      return Outcome.ALREADY_CURRENT;
    }
    item.setEnvelopeBytes(vault.resealForMigration(item));
    item.setAadVersion(VaultItemAad.VERSION_ITEM_V1);
    return Outcome.MIGRATED;
  }
}
