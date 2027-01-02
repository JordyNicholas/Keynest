package dev.keynest.manager.vault;

import dev.keynest.manager.ai.SavedAiKeys;
import dev.keynest.manager.helper.HelperEndings;
import dev.keynest.manager.runtoken.RunTokens;
import dev.keynest.manager.auth.secondfactor.SecondFactorKeys;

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
 * Migrates one vault row to Seal v2 with item AAD v2 (ADR-0024 §5, ADR-0025 §1), and with data key writes to the owner's data key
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
  private final SecondFactorKeys secondFactors;
  private final SavedAiKeys savedAiKeys;
  private final RunTokens runTokens;
  private final HelperEndings helpers;

  public VaultSealMigrator(VaultItemRepository items, UserAccountRepository users, VaultService vault, VaultKeys keys,
    SecondFactorKeys secondFactors, SavedAiKeys savedAiKeys, RunTokens runTokens, HelperEndings helpers) {
    this.helpers = helpers;
    this.runTokens = runTokens;
    this.savedAiKeys = savedAiKeys;
    this.secondFactors = secondFactors;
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
        || !Objects.equals(item.getDataKeySealed(), item.onDataKey()))
        item.setEnvelopeBytes(envelope);
      return Outcome.ALREADY_CURRENT;
    }
    VaultService.store(item, vault.resealForMigration(item));
    return Outcome.MIGRATED;
  }

  /**
   * ADR-0035 §6 and §7: seals one row's metadata (or in the plain mode writes it back plain), with the password sealed
   * again beside it for the row's next generation, in its own transaction, under the owner lock. A row the Seal
   * migration has not moved yet, or whose details cannot be read, is left alone.
   */
  @Transactional
  public Outcome migrateMetadata(UUID itemId) {
    UUID owner = items.findOwnerIdById(itemId).orElse(null);
    if (owner == null || users.findForPolicyUpdate(owner).isEmpty())
      return Outcome.GONE;
    VaultItem item = items.findById(itemId).orElse(null);
    if (item == null || !owner.equals(item.getUserId()))
      return Outcome.GONE;
    if (item.isMetadataUnreadable())
      throw new VaultItemMetadataUnreadable();
    if (!vault.needsMetadataMigration(item))
      return Outcome.ALREADY_CURRENT;
    VaultService.store(item, vault.resealMetadata(item));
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
    VaultService.store(item, vault.resealToActiveDataKey(item));
    return Outcome.MIGRATED;
  }

  /** What {@link #deleteUnusedRetiringDataKeys} did: keys deleted, and unused keys left for a later pass. */
  public record RetiringKeys(int deleted, Set<String> unused) {
    public RetiringKeys {
      unused = Set.copyOf(unused);
    }
  }

  /**
   * ADR-0026 §3: deletes each of {@code userId}'s retiring data keys that no stored item names, judged by the
   * envelopes' authenticated key IDs and never by a bookkeeping column, but only if an earlier pass already found it
   * unused ({@code unusedBefore}). The delay lets a read that loaded an item just before its reseal still find the old
   * key. Runs under the owner lock, so no write of that user runs meanwhile; writes only ever use the active key.
   */
  @Transactional
  public RetiringKeys deleteUnusedRetiringDataKeys(UUID userId, Set<String> unusedBefore) {
    if (users.findForPolicyUpdate(userId).isEmpty())
      return new RetiringKeys(0, Set.of());
    List<String> retiring = keys.retiringDataKeyIds(userId);
    if (retiring.isEmpty())
      return new RetiringKeys(0, Set.of());
    Set<String> named = new HashSet<>();
    for (VaultItemRepository.EnvelopeRow row : items.findEnvelopesByUserId(userId)) {
      VaultKeys.dataKeyIdOf(row.getEnvelopeBytes()).ifPresent(named::add);
      // ADR-0035 §5: the sealed metadata keeps its data key in use too.
      if (row.getMetadataEnvelope() != null)
        VaultKeys.dataKeyIdOf(row.getMetadataEnvelope()).ifPresent(named::add);
    }
    // The owner's second-factor secret (ADR-0029) is sealed with the same data keys.
    secondFactors.dataKeyIdOf(userId).ifPresent(named::add);
    // So are the owner's saved AI provider keys (ADR-0041 §3).
    named.addAll(savedAiKeys.dataKeyIdsOf(userId));
    // And what the owner's run tokens cover (ADR-0043 §3).
    named.addAll(runTokens.dataKeyIdsOf(userId));
    // And everything agent runs keep for the owner (ADR-0047 §5).
    named.addAll(helpers.dataKeyIdsOf(userId));
    int deleted = 0;
    Set<String> unused = new HashSet<>();
    for (String dataKeyId : retiring) {
      if (named.contains(dataKeyId))
        continue;
      if (!unusedBefore.contains(dataKeyId))
        unused.add(dataKeyId);
      else if (keys.deleteRetiringDataKey(userId, dataKeyId))
        deleted++;
    }
    return new RetiringKeys(deleted, unused);
  }
}
