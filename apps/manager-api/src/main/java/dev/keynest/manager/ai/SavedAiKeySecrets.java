package dev.keynest.manager.ai;

import dev.keynest.manager.keyring.VaultKeys;
import dev.keynest.seal.KeynestSeal;
import dev.keynest.seal.SealFormat;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.Objects;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * Seals and opens saved AI provider keys like authenticator secrets (ADR-0041 §3, ADR-0029 §4): always Seal v2, with the
 * key {@link VaultKeys} chooses for the owner, under the AAD {@code "keynest:ai-provider-key:v1" || ownerId (16) ||
 * keyId (16) || rowVersion (8, BE) || providerId (ASCII)}. An envelope moved to another owner, provider, save or version
 * fails to open, so a stored Google key can never be sent to OpenAI.
 */
@Component
final class SavedAiKeySecrets {
  private static final byte[] DOMAIN = "keynest:ai-provider-key:v1".getBytes(StandardCharsets.US_ASCII);
  private final KeynestSeal seal;
  private final VaultKeys keys;

  SavedAiKeySecrets(KeynestSeal seal, VaultKeys keys) {
    this.seal = Objects.requireNonNull(seal, "seal");
    this.keys = Objects.requireNonNull(keys, "keys");
  }

  /** Seals {@code key}; runs inside the owner's write transaction, under the owner lock. */
  byte[] seal(UUID owner, UUID keyId, long rowVersion, String providerId, byte[] key) {
    try (VaultKeys.WriteKey write = keys.forWrite(owner)) {
      return write.seal(seal, key, aad(owner, keyId, rowVersion, providerId), true);
    }
  }

  /**
   * Opens a saved key; the caller clears the returned bytes. With the keyring on, an envelope that names no data key is
   * never opened. {@code dev.keynest.seal.SealAuthenticationException} means that the owner's key was there and the
   * envelope is not what it sealed for this row; any other failure says nothing about the row.
   */
  byte[] open(SavedAiKeyStore.Row row) {
    if (keys.keyringEnabled() && VaultKeys.dataKeyIdOf(row.sealedKey()).isEmpty())
      throw new IllegalStateException("saved key refused: it names no data key");
    byte[] key = keys.forRead(row.ownerId(), row.sealedKey());
    try {
      return seal.open(row.sealedKey(), key, aad(row.ownerId(), row.keyId(), row.rowVersion(), row.providerId()),
        EnumSet.of(SealFormat.V2));
    } finally {
      Arrays.fill(key, (byte) 0);
    }
  }

  static byte[] aad(UUID owner, UUID keyId, long rowVersion, String providerId) {
    Objects.requireNonNull(owner, "owner");
    Objects.requireNonNull(keyId, "keyId");
    if (rowVersion < 1)
      throw new IllegalArgumentException("row version must be at least 1");
    byte[] provider = providerId.getBytes(StandardCharsets.US_ASCII);
    return ByteBuffer.allocate(DOMAIN.length + 32 + Long.BYTES + provider.length).put(DOMAIN)
      .putLong(owner.getMostSignificantBits()).putLong(owner.getLeastSignificantBits())
      .putLong(keyId.getMostSignificantBits()).putLong(keyId.getLeastSignificantBits()).putLong(rowVersion)
      .put(provider).array();
  }
}
