package dev.keynest.manager.anchor;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.Objects;
import java.util.UUID;

/**
 * Anchor key derivation and MACs (ADR-0025 §2). A user's log key is 32 bytes of HKDF-SHA-256 (RFC 5869) with the
 * master key as input key material, the salt {@code keynest-state/v1} and the info {@code keynest-anchor/v1/user}
 * followed by the user ID as 16 bytes. HKDF's info labels keep these keys apart from every other use of the master key.
 */
final class AnchorKeys {

  static final int KEY_LENGTH = 32;
  static final int MAC_LENGTH = 32;
  private static final String HMAC = "HmacSHA256";
  private static final byte[] SALT = "keynest-state/v1".getBytes(StandardCharsets.US_ASCII);
  private static final byte[] USER_INFO = "keynest-anchor/v1/user".getBytes(StandardCharsets.US_ASCII);

  private AnchorKeys() {
  }

  /** The log key of {@code userId} under {@code masterKey}. The caller clears both. */
  static byte[] userKey(byte[] masterKey, UUID userId) {
    Objects.requireNonNull(masterKey, "masterKey");
    byte[] info = ByteBuffer.allocate(USER_INFO.length + 16).put(USER_INFO).putLong(userId.getMostSignificantBits())
      .putLong(userId.getLeastSignificantBits()).array();
    return hkdf(SALT, masterKey, info, KEY_LENGTH);
  }

  /** HKDF-SHA-256 extract and expand (RFC 5869). */
  static byte[] hkdf(byte[] salt, byte[] inputKey, byte[] info, int length) {
    if (length < 1 || length > 255 * MAC_LENGTH)
      throw new IllegalArgumentException("bad HKDF length");
    byte[] pseudoRandomKey = hmac(salt, inputKey);
    byte[] output = new byte[length];
    byte[] block = new byte[0];
    try {
      int offset = 0;
      for (int counter = 1; offset < length; counter++) {
        byte[] message = ByteBuffer.allocate(block.length + info.length + 1).put(block).put(info).put((byte) counter)
          .array();
        Arrays.fill(block, (byte) 0);
        block = hmac(pseudoRandomKey, message);
        Arrays.fill(message, (byte) 0);
        int take = Math.min(block.length, length - offset);
        System.arraycopy(block, 0, output, offset, take);
        offset += take;
      }
      return output;
    } finally {
      Arrays.fill(pseudoRandomKey, (byte) 0);
      Arrays.fill(block, (byte) 0);
    }
  }

  /** HMAC-SHA-256 of the concatenated {@code parts}. */
  static byte[] hmac(byte[] key, byte[]... parts) {
    try {
      Mac mac = Mac.getInstance(HMAC);
      mac.init(new SecretKeySpec(key, HMAC));
      for (byte[] part : parts)
        mac.update(part);
      return mac.doFinal();
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("HMAC-SHA-256 is unavailable", e);
    }
  }
}
