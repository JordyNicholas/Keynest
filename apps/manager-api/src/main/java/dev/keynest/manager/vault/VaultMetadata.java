package dev.keynest.manager.vault;

import java.time.Instant;
import java.util.UUID;

/**
 * Read projection: deliberately excludes ciphertext, owner identity and all secrets. {@code unavailable} marks an item
 * that differs from the rollback anchor (ADR-0025) or whose kind and policy ID disagree (ADR-0031 §2): only its ID and
 * {@code unavailableReason} are shown. {@code kind}, {@code codesLeft} and {@code forItem} are ADR-0031's.
 */
public record VaultMetadata(UUID id, String label, String url, String username, String policyId, Instant expiresAt,
  Instant lastRotatedAt, Integer notifyBeforeDays, Instant createdAt, Instant updatedAt, boolean unavailable,
  String kind, Integer codesLeft, UUID forItem, String unavailableReason, Boolean forItemDeleted) {

  VaultMetadata(UUID id, String label, String url, String username, String policyId, Instant expiresAt,
    Instant lastRotatedAt, Integer notifyBeforeDays, Instant createdAt, Instant updatedAt, boolean unavailable,
    String kind, Integer codesLeft, UUID forItem, String unavailableReason) {
    this(id, label, url, username, policyId, expiresAt, lastRotatedAt, notifyBeforeDays, createdAt, updatedAt,
      unavailable, kind, codesLeft, forItem, unavailableReason, null);
  }

  static VaultMetadata of(VaultMetadataQueries.Listed listed) {
    return of(listed, java.util.Set.of());
  }

  /** {@code deletedLogins}: the owner's logins in Recently deleted, so a link to one is flagged (ADR-0036 §2). */
  static VaultMetadata of(VaultMetadataQueries.Listed listed, java.util.Set<UUID> deletedLogins) {
    VaultAnchorRow row = listed.row();
    VaultItemMetadata details = listed.metadata();
    if (details == null)
      return new VaultMetadata(row.id(), null, null, null, null, null, null, null, null, null, true, null, null, null,
        VaultService.VaultItemView.METADATA_UNREADABLE);
    if (!agrees(listed))
      return new VaultMetadata(row.id(), null, null, null, null, null, null, null, null, null, true, null, null, null,
        VaultService.VaultItemView.KIND_MISMATCH);
    return new VaultMetadata(row.id(), details.label(), details.url(), details.username(), details.policyId(),
      row.expiresAt(), row.lastRotatedAt(), row.notifyBeforeDays(), row.createdAt(), row.updatedAt(), false,
      listed.kind(), listed.codesLeft(), listed.forItem(), null,
      listed.forItem() != null && deletedLogins.contains(listed.forItem()) ? Boolean.TRUE : null);
  }

  static VaultMetadata unavailable(UUID id) {
    return new VaultMetadata(id, null, null, null, null, null, null, null, null, null, true, null, null, null,
      VaultService.VaultItemView.ROLLBACK_ANCHOR);
  }

  static boolean agrees(VaultMetadataQueries.Listed listed) {
    return listed.metadata() != null && VaultItemKinds.agrees(listed.kind(), listed.metadata().policyId());
  }

  public record Summary(UUID id, String label, String url, Instant expiresAt, Instant createdAt, Instant updatedAt,
    boolean unavailable, String kind) {

    static Summary of(VaultMetadataQueries.Listed listed) {
      VaultAnchorRow row = listed.row();
      if (!agrees(listed))
        return unavailable(row.id());
      return new Summary(row.id(), listed.metadata().label(), listed.metadata().url(), row.expiresAt(), row.createdAt(),
        row.updatedAt(), false, listed.kind());
    }

    static Summary unavailable(UUID id) {
      return new Summary(id, null, null, null, null, null, true, null);
    }
  }
  public record Counts(long total, long expired, long soon, long upcoming, long later, long unset) {
    public long needsAttention() {
      return expired + soon;
    }
  }
}
