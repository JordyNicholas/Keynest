package dev.keynest.manager.vault;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Objects;
import java.util.UUID;

/**
 * Canonical AAD encoding for binding an envelope to its owner, item and policy. Item AAD v2 also binds the row's
 * generation (ADR-0025 §1), so a reveal proves which generation the envelope was sealed for.
 */
final class VaultItemAad {

  static final int VERSION_ITEM_V1 = 1;
  static final int VERSION_ITEM_V2 = 2;
  static final int VERSION_ITEM_V3 = 3;
  private static final byte[] DOMAIN = "keynest:vault-item".getBytes(StandardCharsets.US_ASCII);
  private static final byte[] METADATA_DOMAIN = "keynest:vault-item-metadata".getBytes(StandardCharsets.US_ASCII);
  private static final int METADATA_V1 = 1;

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

  /**
   * Item AAD v3 (ADR-0035 §3): {@code "keynest:vault-item" || 0x03 || userId (16) || itemId (16) || familyLen (4, BE) ||
   * family || SHA-256(full policy ID) (32) || generation (8, BE)}. The plain {@code policy_id} column holds only the
   * family; the full ID is in the sealed metadata, and its digest ties the two together.
   */
  static byte[] itemV3(UUID userId, UUID itemId, String family, String fullPolicyId, long generation) {
    Objects.requireNonNull(userId, "userId");
    Objects.requireNonNull(itemId, "itemId");
    Objects.requireNonNull(family, "family");
    Objects.requireNonNull(fullPolicyId, "fullPolicyId");
    if (generation < 1)
      throw new IllegalArgumentException("generation must be at least 1");
    byte[] familyBytes = family.getBytes(StandardCharsets.UTF_8);
    byte[] digest = sha256(fullPolicyId.getBytes(StandardCharsets.UTF_8));

    return ByteBuffer
      .allocate(DOMAIN.length + 1 + 16 + 16 + Integer.BYTES + familyBytes.length + digest.length + Long.BYTES)
      .put(DOMAIN).put((byte) VERSION_ITEM_V3).putLong(userId.getMostSignificantBits())
      .putLong(userId.getLeastSignificantBits()).putLong(itemId.getMostSignificantBits())
      .putLong(itemId.getLeastSignificantBits()).putInt(familyBytes.length).put(familyBytes).put(digest)
      .putLong(generation).array();
  }

  /**
   * The sealed metadata's AAD (ADR-0035 §1): {@code "keynest:vault-item-metadata" || 0x01 || userId (16) || itemId (16)
   * || generation (8, BE)}. Binding the generation means an older metadata envelope of the same item no longer opens.
   */
  static byte[] metadataV1(UUID userId, UUID itemId, long generation) {
    Objects.requireNonNull(userId, "userId");
    Objects.requireNonNull(itemId, "itemId");
    if (generation < 1)
      throw new IllegalArgumentException("generation must be at least 1");
    return ByteBuffer.allocate(METADATA_DOMAIN.length + 1 + 16 + 16 + Long.BYTES).put(METADATA_DOMAIN)
      .put((byte) METADATA_V1).putLong(userId.getMostSignificantBits()).putLong(userId.getLeastSignificantBits())
      .putLong(itemId.getMostSignificantBits()).putLong(itemId.getLeastSignificantBits()).putLong(generation).array();
  }

  private static byte[] sha256(byte[] bytes) {
    try {
      return MessageDigest.getInstance("SHA-256").digest(bytes);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 unavailable", e);
    }
  }
}
