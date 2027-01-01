package dev.keynest.manager.runtoken;

import dev.keynest.manager.keyring.VaultKeys;
import dev.keynest.seal.KeynestSeal;
import dev.keynest.seal.SealFormat;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.Objects;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * Seals and opens what a run token covers (ADR-0043 §3): always Seal v2, with the key {@link VaultKeys} chooses for the
 * owner, under the AAD {@code "keynest:run-token:v1" || ownerId (16) || tokenId (16) || digest (32) || expiresAt (8,
 * epoch seconds) || rowVersion (8)}, numbers big-endian. So someone who can write to the database but lacks the vault
 * keys can't add a token, change its items, move it to another owner or make it last longer.
 */
@Component
final class RunTokenSecrets {
  static final int DIGEST_BYTES = 32;
  private static final byte[] DOMAIN = "keynest:run-token:v1".getBytes(StandardCharsets.US_ASCII);
  private final KeynestSeal seal;
  private final VaultKeys keys;

  RunTokenSecrets(KeynestSeal seal, VaultKeys keys) {
    this.seal = Objects.requireNonNull(seal, "seal");
    this.keys = Objects.requireNonNull(keys, "keys");
  }

  /** Runs inside the owner's write transaction, under the owner lock. */
  byte[] seal(RunTokenDetails details, UUID owner, UUID tokenId, byte[] digest, Instant expiresAt, long rowVersion) {
    byte[] plain = details.toJson();
    try (VaultKeys.WriteKey write = keys.forWrite(owner)) {
      return write.seal(seal, plain, aad(owner, tokenId, digest, expiresAt, rowVersion), true);
    } finally {
      Arrays.fill(plain, (byte) 0);
    }
  }

  /**
   * Opens a row's details. {@code dev.keynest.seal.SealAuthenticationException} means that the owner's key was there and
   * the row is not what it sealed; {@code DataKeyWrapFailure} that the keyring gave no key.
   */
  RunTokenDetails open(RunTokenStore.Row row) {
    byte[] key = keys.forRead(row.ownerId(), row.sealed());
    byte[] plain = null;
    try {
      plain = seal.open(row.sealed(), key,
        aad(row.ownerId(), row.tokenId(), row.digest(), row.expiresAt(), row.rowVersion()), EnumSet.of(SealFormat.V2));
      return RunTokenDetails.fromJson(plain);
    } finally {
      Arrays.fill(key, (byte) 0);
      if (plain != null)
        Arrays.fill(plain, (byte) 0);
    }
  }

  static byte[] aad(UUID owner, UUID tokenId, byte[] digest, Instant expiresAt, long rowVersion) {
    if (digest.length != DIGEST_BYTES || rowVersion < 1)
      throw new IllegalArgumentException("run token row not valid");
    return ByteBuffer.allocate(DOMAIN.length + 32 + DIGEST_BYTES + 2 * Long.BYTES).put(DOMAIN)
      .putLong(owner.getMostSignificantBits()).putLong(owner.getLeastSignificantBits())
      .putLong(tokenId.getMostSignificantBits()).putLong(tokenId.getLeastSignificantBits()).put(digest)
      .putLong(expiresAt.getEpochSecond()).putLong(rowVersion).array();
  }
}
