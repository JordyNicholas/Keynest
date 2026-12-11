package dev.keynest.manager.keyring;

import dev.keynest.seal.KeynestSeal;
import dev.keynest.seal.SealAuthenticationException;
import dev.keynest.seal.SealFormatException;
import dev.keynest.seal.SealV2Envelope;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Wraps and unwraps per-user data keys under a master key (ADR-0026 part 1). A wrapped data key is a Seal v2 envelope
 * (suite {@code 0x0001}) whose authenticated key ID names the master key, with the caller AAD
 * {@code "keynest:user-data-key" || 0x01 || userId (16) || dataKeyId (16)}. A wrapped key moved to another user or
 * relabelled fails to unwrap. Every refusal of a key ID or wrapped key is a {@link DataKeyWrapFailure} with a fixed
 * message. Keys of the wrong length passed to {@link #wrap} are a caller error ({@link IllegalArgumentException}).
 */
public final class DataKeyWrapping {

  /** Master and data keys are 256-bit AES keys. */
  public static final int KEY_LENGTH = 32;
  static final int AAD_VERSION = 1;
  private static final byte[] DOMAIN = "keynest:user-data-key".getBytes(StandardCharsets.US_ASCII);

  /**
   * Looks up master key bytes by master key ID; empty when the keyring does not hold that key. Each call returns a
   * fresh copy that the caller owns: {@link #unwrap} clears it after use.
   */
  @FunctionalInterface
  public interface MasterKeyLookup {
    Optional<byte[]> find(String masterKeyId);
  }

  private final KeynestSeal seal;

  public DataKeyWrapping(KeynestSeal seal) {
    this.seal = Objects.requireNonNull(seal, "seal");
  }

  /** Wraps {@code dataKey} for {@code userId} under the named master key and returns the envelope bytes. */
  public byte[] wrap(String masterKeyId, byte[] masterKey, UUID userId, String dataKeyId, byte[] dataKey) {
    Objects.requireNonNull(masterKey, "masterKey");
    Objects.requireNonNull(dataKey, "dataKey");
    if (!KeyringKeyIds.isMasterKeyId(masterKeyId))
      throw new DataKeyWrapFailure(DataKeyWrapFailure.Reason.WRONG_KEY_KIND);
    if (masterKey.length != KEY_LENGTH || dataKey.length != KEY_LENGTH)
      throw new IllegalArgumentException("keys must be 32 bytes");
    byte[] aad = aad(userId, dataKeyId);
    return seal.sealV2(dataKey, masterKey, masterKeyId, aad).toBytes();
  }

  /**
   * Unwraps a data key for {@code userId} and {@code dataKeyId}. The master key is the one the envelope's authenticated
   * key ID names; only {@code mk:} IDs are accepted.
   */
  public byte[] unwrap(byte[] wrapped, UUID userId, String dataKeyId, MasterKeyLookup masterKeys) {
    Objects.requireNonNull(wrapped, "wrapped");
    Objects.requireNonNull(masterKeys, "masterKeys");
    byte[] aad = aad(userId, dataKeyId);
    SealV2Envelope envelope;
    try {
      envelope = SealV2Envelope.fromBytes(wrapped);
    } catch (SealFormatException e) {
      throw new DataKeyWrapFailure(DataKeyWrapFailure.Reason.MALFORMED);
    }
    String masterKeyId = envelope.keyId();
    if (!KeyringKeyIds.isMasterKeyId(masterKeyId))
      throw new DataKeyWrapFailure(DataKeyWrapFailure.Reason.WRONG_KEY_KIND);
    byte[] masterKey = masterKeys.find(masterKeyId)
      .orElseThrow(() -> new DataKeyWrapFailure(DataKeyWrapFailure.Reason.UNKNOWN_MASTER_KEY));
    byte[] dataKey;
    try {
      if (masterKey.length != KEY_LENGTH)
        throw new DataKeyWrapFailure(DataKeyWrapFailure.Reason.UNKNOWN_MASTER_KEY);
      dataKey = seal.openV2(envelope, masterKey, aad);
    } catch (SealAuthenticationException e) {
      throw new DataKeyWrapFailure(DataKeyWrapFailure.Reason.AUTHENTICATION);
    } finally {
      Arrays.fill(masterKey, (byte) 0);
    }
    if (dataKey.length != KEY_LENGTH) {
      Arrays.fill(dataKey, (byte) 0);
      throw new DataKeyWrapFailure(DataKeyWrapFailure.Reason.MALFORMED);
    }
    return dataKey;
  }

  /** The caller AAD that binds a wrapped data key to its user and data key ID. */
  static byte[] aad(UUID userId, String dataKeyId) {
    Objects.requireNonNull(userId, "userId");
    byte[] id = KeyringKeyIds.dataKeyIdBytes(dataKeyId);
    return ByteBuffer.allocate(DOMAIN.length + 1 + 16 + KeyringKeyIds.ID_BYTES).put(DOMAIN).put((byte) AAD_VERSION)
      .putLong(userId.getMostSignificantBits()).putLong(userId.getLeastSignificantBits()).put(id).array();
  }
}
