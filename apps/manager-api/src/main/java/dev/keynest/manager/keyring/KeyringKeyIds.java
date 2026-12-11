package dev.keynest.manager.keyring;

import java.util.HexFormat;
import java.util.Objects;

/**
 * Key IDs of the keyring (ADR-0026 part 1): master keys are {@code mk:} and data keys {@code dk:}, each followed by
 * exactly 32 lowercase hex characters. A legacy server-wide key ID may not use either prefix.
 */
public final class KeyringKeyIds {

  public static final String MASTER_PREFIX = "mk:";
  public static final String DATA_PREFIX = "dk:";
  static final int ID_BYTES = 16;
  private static final int HEX_LENGTH = ID_BYTES * 2;
  private static final HexFormat HEX = HexFormat.of();

  private KeyringKeyIds() {
  }

  /** True only for {@code mk:} followed by exactly 32 lowercase hex characters. */
  public static boolean isMasterKeyId(String keyId) {
    return hasForm(keyId, MASTER_PREFIX);
  }

  /** True only for {@code dk:} followed by exactly 32 lowercase hex characters. */
  public static boolean isDataKeyId(String keyId) {
    return hasForm(keyId, DATA_PREFIX);
  }

  /** True when a legacy key ID would collide with a keyring prefix, which refuses startup. */
  public static boolean collidesWithKeyringPrefix(String legacyKeyId) {
    Objects.requireNonNull(legacyKeyId, "legacyKeyId");
    return legacyKeyId.startsWith(MASTER_PREFIX) || legacyKeyId.startsWith(DATA_PREFIX);
  }

  /** The 16 bytes that a valid data key ID encodes. */
  static byte[] dataKeyIdBytes(String dataKeyId) {
    if (!isDataKeyId(dataKeyId))
      throw new DataKeyWrapFailure(DataKeyWrapFailure.Reason.WRONG_KEY_KIND);
    return HEX.parseHex(dataKeyId, DATA_PREFIX.length(), dataKeyId.length());
  }

  /** The data key ID for 16 ID bytes. */
  public static String dataKeyId(byte[] idBytes) {
    return DATA_PREFIX + hex(idBytes);
  }

  /** The master key ID for 16 ID bytes. */
  public static String masterKeyId(byte[] idBytes) {
    return MASTER_PREFIX + hex(idBytes);
  }

  private static String hex(byte[] idBytes) {
    Objects.requireNonNull(idBytes, "idBytes");
    if (idBytes.length != ID_BYTES)
      throw new IllegalArgumentException("key ID bytes must be 16 bytes");
    return HEX.formatHex(idBytes);
  }

  private static boolean hasForm(String keyId, String prefix) {
    if (keyId == null || keyId.length() != prefix.length() + HEX_LENGTH || !keyId.startsWith(prefix))
      return false;
    for (int i = prefix.length(); i < keyId.length(); i++) {
      char c = keyId.charAt(i);
      if (!(c >= '0' && c <= '9' || c >= 'a' && c <= 'f'))
        return false;
    }
    return true;
  }
}
