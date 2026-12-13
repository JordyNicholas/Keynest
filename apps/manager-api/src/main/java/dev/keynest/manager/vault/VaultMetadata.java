package dev.keynest.manager.vault;

import java.time.Instant;
import java.util.UUID;

/**
 * Read projection: deliberately excludes ciphertext, owner identity and all secrets. {@code unavailable} marks an item
 * that differs from the rollback anchor (ADR-0025): only its ID is shown.
 */
public record VaultMetadata(UUID id, String label, String url, String username, String policyId, Instant expiresAt,
  Instant lastRotatedAt, Integer notifyBeforeDays, Instant createdAt, Instant updatedAt, boolean unavailable) {

  static VaultMetadata of(VaultAnchorRow row) {
    return new VaultMetadata(row.id(), row.label(), row.url(), row.username(), row.policyId(), row.expiresAt(),
      row.lastRotatedAt(), row.notifyBeforeDays(), row.createdAt(), row.updatedAt(), false);
  }

  static VaultMetadata unavailable(UUID id) {
    return new VaultMetadata(id, null, null, null, null, null, null, null, null, null, true);
  }

  public record Summary(UUID id, String label, String url, Instant expiresAt, Instant createdAt, Instant updatedAt,
    boolean unavailable) {

    static Summary of(VaultAnchorRow row) {
      return new Summary(row.id(), row.label(), row.url(), row.expiresAt(), row.createdAt(), row.updatedAt(), false);
    }

    static Summary unavailable(UUID id) {
      return new Summary(id, null, null, null, null, null, true);
    }
  }
  public record Counts(long total, long expired, long soon, long upcoming, long later, long unset) {
    public long needsAttention() {
      return expired + soon;
    }
  }
}
