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
  String kind, Integer codesLeft, UUID forItem, String unavailableReason) {

  static VaultMetadata of(VaultMetadataQueries.Listed listed) {
    VaultAnchorRow row = listed.row();
    if (!agrees(listed))
      return new VaultMetadata(row.id(), null, null, null, null, null, null, null, null, null, true, null, null, null,
        VaultService.VaultItemView.KIND_MISMATCH);
    return new VaultMetadata(row.id(), row.label(), row.url(), row.username(), row.policyId(), row.expiresAt(),
      row.lastRotatedAt(), row.notifyBeforeDays(), row.createdAt(), row.updatedAt(), false, listed.kind(),
      listed.codesLeft(), listed.forItem(), null);
  }

  static VaultMetadata unavailable(UUID id) {
    return new VaultMetadata(id, null, null, null, null, null, null, null, null, null, true, null, null, null,
      VaultService.VaultItemView.ROLLBACK_ANCHOR);
  }

  static boolean agrees(VaultMetadataQueries.Listed listed) {
    return VaultItemKinds.agrees(listed.kind(), listed.row().policyId());
  }

  public record Summary(UUID id, String label, String url, Instant expiresAt, Instant createdAt, Instant updatedAt,
    boolean unavailable, String kind) {

    static Summary of(VaultMetadataQueries.Listed listed) {
      VaultAnchorRow row = listed.row();
      if (!agrees(listed))
        return unavailable(row.id());
      return new Summary(row.id(), row.label(), row.url(), row.expiresAt(), row.createdAt(), row.updatedAt(), false,
        listed.kind());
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
