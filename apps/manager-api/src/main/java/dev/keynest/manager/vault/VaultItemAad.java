package dev.keynest.manager.vault;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.UUID;

/**
 * Canonical AAD encoding for binding an envelope to its owner, item and policy. Item AAD v2 also binds the row's
 * generation (ADR-0025 §1), so a reveal proves which generation the envelope was sealed for.
 */
final class VaultItemAad {

  static final int VERSION_ITEM_V1 = 1;
  static final int VERSION_ITEM_V2 = 2;
  private static final byte[] DOMAIN = "keynest:vault-item".getBytes(StandardCharsets.US_ASCII);

  private VaultItemAad() {
  }

  static byte[] itemV1(UUID userId, UUID itemId, String policyId) {
    Objects.requireNonNull(userId, "userId");
    Objects.requireNonNull(itemId, "itemId");
    Objects.requireNonNull(policyId, "policyId");
    byte[] policy = policyId.getBytes(StandardCharsets.UTF_8);

    return ByteBuffer.allocate(DOMAIN.length + 1 + 16 + 16 + Integer.BYTES + policy.length).put(DOMAIN)
      .put((byte) VERSION_ITEM_V1).putLong(userId.getMostSignificantBits()).putLong(userId.getLeastSignificantBits())
      .putLong(itemId.getMostSignificantBits()).putLong(itemId.getLeastSignificantBits()).putInt(policy.length)
      .put(policy).array();
  }

  /**
   * Item AAD v2 (ADR-0025 §1): {@code "keynest:vault-item" || 0x02 || userId (16) || itemId (16) || policyIdLen (4, BE)
   * || policyId || generation (8, BE)}.
   */
  static byte[] itemV2(UUID userId, UUID itemId, String policyId, long generation) {
    Objects.requireNonNull(userId, "userId");
    Objects.requireNonNull(itemId, "itemId");
    Objects.requireNonNull(policyId, "policyId");
    if (generation < 1)
      throw new IllegalArgumentException("generation must be at least 1");
    byte[] policy = policyId.getBytes(StandardCharsets.UTF_8);

    return ByteBuffer.allocate(DOMAIN.length + 1 + 16 + 16 + Integer.BYTES + policy.length + Long.BYTES).put(DOMAIN)
      .put((byte) VERSION_ITEM_V2).putLong(userId.getMostSignificantBits()).putLong(userId.getLeastSignificantBits())
      .putLong(itemId.getMostSignificantBits()).putLong(itemId.getLeastSignificantBits()).putInt(policy.length)
      .put(policy).putLong(generation).array();
  }
}
