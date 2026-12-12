package dev.keynest.manager.vault;

import dev.keynest.manager.auth.UserAccountRepository;
import dev.keynest.manager.keyring.VaultKeys;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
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
  private final VaultKeys keys;

  public VaultSealMigrator(VaultItemRepository items, UserAccountRepository users, VaultService vault, VaultKeys keys) {
    this.items = items;
    this.users = users;
    this.vault = vault;
    this.keys = keys;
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

  /**
   * ADR-0026 §3: moves one row from a retiring data key of its owner to the owner's active data key, in its own
   * transaction, under the owner lock. Rows on any other key are left alone.
   */
  @Transactional
  public Outcome resealDataKey(UUID itemId) {
    UUID owner = items.findOwnerIdById(itemId).orElse(null);
    if (owner == null || users.findForPolicyUpdate(owner).isEmpty())
      return Outcome.GONE;
    VaultItem item = items.findById(itemId).orElse(null);
    if (item == null || !owner.equals(item.getUserId()))
      return Outcome.GONE;
    if (!vault.needsDataKeyReseal(item))
      return Outcome.ALREADY_CURRENT;
    item.setEnvelopeBytes(vault.resealToActiveDataKey(item));
    item.setAadVersion(VaultItemAad.VERSION_ITEM_V1);
    return Outcome.MIGRATED;
  }

  /**
   * ADR-0026 §3: deletes each of {@code userId}'s retiring data keys that no stored item names, judged by the
   * envelopes' authenticated key IDs and never by a bookkeeping column. Runs under the owner lock, so no write of that
   * user runs meanwhile; writes only ever use the active key. Returns how many keys were deleted.
   */
  @Transactional
  public int deleteUnusedRetiringDataKeys(UUID userId) {
    if (users.findForPolicyUpdate(userId).isEmpty())
      return 0;
    List<String> retiring = keys.retiringDataKeyIds(userId);
    if (retiring.isEmpty())
      return 0;
    Set<String> named = new HashSet<>();
    for (VaultItemRepository.EnvelopeRow row : items.findEnvelopesByUserId(userId))
      VaultKeys.dataKeyIdOf(row.getEnvelopeBytes()).ifPresent(named::add);
    int deleted = 0;
    for (String dataKeyId : retiring)
      if (!named.contains(dataKeyId) && keys.deleteRetiringDataKey(userId, dataKeyId))
        deleted++;
    return deleted;
  }
}
