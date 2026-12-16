package dev.keynest.manager.auth.secondfactor;

import dev.keynest.manager.keyring.VaultKeys;
import dev.keynest.seal.KeynestSeal;
import dev.keynest.seal.SealFormat;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * Seals and opens authenticator secrets like Vault items (ADR-0029 §4): always Seal v2, with the key {@link VaultKeys}
 * chooses for the owner (the owner's data key with the keyring on, the environment key with it off), under the AAD
 * {@code "keynest:second-factor:v1" || ownerId (16) || rowVersion (8, BE)}. The AAD has its own domain, so a secret
 * cannot be swapped with an item or with another owner's secret, and the row version makes an older envelope of the
 * same owner refuse to open.
 */
@Component
public final class SecondFactorSecrets {
  private static final byte[] DOMAIN = "keynest:second-factor:v1".getBytes(StandardCharsets.US_ASCII);
  private final KeynestSeal seal;
  private final VaultKeys keys;

  SecondFactorSecrets(KeynestSeal seal, VaultKeys keys) {
    this.seal = Objects.requireNonNull(seal, "seal");
    this.keys = Objects.requireNonNull(keys, "keys");
  }

  /** Seals {@code secret} for {@code owner} at {@code rowVersion}; runs inside the owner's write transaction. */
  byte[] seal(UUID owner, byte[] secret, long rowVersion) {
    try (VaultKeys.WriteKey key = keys.forWrite(owner)) {
      return key.seal(seal, secret, aad(owner, rowVersion), true);
    }
  }

  /** Opens the owner's sealed secret; the caller clears the returned bytes. */
  byte[] open(UUID owner, byte[] envelope, long rowVersion) {
    byte[] key = keys.forRead(owner, envelope);
    try {
      return seal.open(envelope, key, aad(owner, rowVersion), EnumSet.of(SealFormat.V2));
    } finally {
      Arrays.fill(key, (byte) 0);
    }
  }

  /** The per-user data key an envelope names, for the keyring's reseal bookkeeping. */
  static Optional<String> dataKeyIdOf(byte[] envelope) {
    return VaultKeys.dataKeyIdOf(envelope);
  }

  boolean namesRetiringDataKey(UUID owner, byte[] envelope) {
    return keys.namesRetiringDataKey(owner, envelope);
  }

  /** Whether writes now use per-user data keys, so an envelope under the legacy key should move. */
  boolean dataKeyWrites() {
    return keys.dataKeyWrites();
  }

  static byte[] aad(UUID owner, long rowVersion) {
    Objects.requireNonNull(owner, "owner");
    if (rowVersion < 1)
      throw new IllegalArgumentException("row version must be at least 1");
    return ByteBuffer.allocate(DOMAIN.length + 16 + Long.BYTES).put(DOMAIN).putLong(owner.getMostSignificantBits())
      .putLong(owner.getLeastSignificantBits()).putLong(rowVersion).array();
  }
}
