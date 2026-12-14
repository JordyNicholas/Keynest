package dev.keynest.manager.keyring;

import dev.keynest.manager.config.KeyringProperties;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Locale;
import java.util.Objects;

/**
 * One-time codes for keyring operations (ADR-0026 §3).
 *
 * <p>
 * A code is {@code HMAC-SHA-256(K, input)} truncated to 80 bits and written as 16 base32 characters (RFC 4648 alphabet,
 * upper case, no padding). {@code K} is 32 bytes of HKDF-SHA-256 (RFC 5869) with the active master key as input key
 * material, an empty salt and the info {@code "keynest-keyring/v1/" + action}, so a code for one action never works for
 * another. The MAC input binds the scope and the keyring's state:
 *
 * <pre>
 * scopeLength (1) || scope (UTF-8) || epoch (16) || counter (8, big-endian)
 * </pre>
 *
 * A database writer sees none of these inputs and does not know the key. The operation counter grows with every
 * operation and the epoch changes with every restore or unlock change, so a used code never matches again.
 */
public final class KeyringCodes {

  /** The scope of an action that covers every user, such as a master key rotation. */
  public static final String ALL = "all";
  /** The value that asks a start to issue a code and stop. */
  public static final String REQUEST = KeyringProperties.REQUEST;
  static final int CODE_LENGTH = 16;
  private static final int CODE_BYTES = 10;
  private static final int KEY_BYTES = 32;
  private static final String HMAC = "HmacSHA256";
  private static final char[] BASE32 = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567".toCharArray();

  /** The keyring operations that take a code in this release. */
  public enum Action {
    /** Activates the pending master key (ADR-0026 §3). */
    ROTATE("rotate"),
    /** Acknowledges that a rotation activates a key no confirmed backup holds. */
    ROTATE_UNBACKED("rotate-unbacked"),
    /** Records that the state directory was backed up since the last rotation. */
    BACKUP_CONFIRMED("backup-confirmed"),
    /** Rotates the data keys of one user or of every user (ADR-0026 §3); the scope is a user ID or {@code all}. */
    ROTATE_DATA_KEYS("rotate-data-keys"),
    /**
     * The compromise procedure (ADR-0026 §3): replaces every master key in use and every data key, and removes the old
     * master keys' bytes once nothing needs them.
     */
    COMPROMISE("compromise"),
    /** Restores a keyring backup (ADR-0026 §5). Its key and MAC input differ: see {@link KeyringBackups}. */
    RESTORE("restore"),
    /**
     * Changes the unlock secret or switches the keyring file's mode (ADR-0026 §2); the scope is the target mode,
     * {@code none} or {@code passphrase}.
     */
    UNLOCK_CHANGE("unlock-change");

    private final String id;

    Action(String id) {
      this.id = id;
    }

    /** The name used in the setting {@code keynest.keyring.<id>}, the HKDF label and the code file name. */
    public String id() {
      return id;
    }

    String label() {
      return "keynest-keyring/v1/" + id;
    }
  }

  private KeyringCodes() {
  }

  /** The code for {@code action} on {@code scope} in the keyring state {@code epoch} and {@code counter}. */
  static String compute(byte[] masterKey, Action action, String scope, byte[] epoch, long counter) {
    Objects.requireNonNull(masterKey, "masterKey");
    Objects.requireNonNull(action, "action");
    byte[] scopeBytes = Objects.requireNonNull(scope, "scope").getBytes(StandardCharsets.UTF_8);
    if (scopeBytes.length == 0 || scopeBytes.length > 255)
      throw new IllegalArgumentException("scope must be 1 to 255 bytes");
    if (epoch.length != KeyringFile.EPOCH_BYTES)
      throw new IllegalArgumentException("epoch must be 16 bytes");
    if (counter < 0)
      throw new IllegalArgumentException("counter must not be negative");
    byte[] input = ByteBuffer.allocate(1 + scopeBytes.length + epoch.length + Long.BYTES).put((byte) scopeBytes.length)
      .put(scopeBytes).put(epoch).putLong(counter).array();
    return compute(masterKey, action, input);
  }

  /**
   * The code for {@code action} over an action-specific MAC {@code input}: the restore code (ADR-0026 §5), whose key
   * comes from the backup's active master key and whose input binds the backup, the current keyring and the merge.
   */
  static String compute(byte[] masterKey, Action action, byte[] input) {
    Objects.requireNonNull(masterKey, "masterKey");
    Objects.requireNonNull(action, "action");
    Objects.requireNonNull(input, "input");
    byte[] key = hkdf(masterKey, action.label().getBytes(StandardCharsets.US_ASCII), KEY_BYTES);
    byte[] mac = null;
    try {
      mac = hmac(key, input);
      return base32(Arrays.copyOf(mac, CODE_BYTES));
    } finally {
      Arrays.fill(key, (byte) 0);
      if (mac != null)
        Arrays.fill(mac, (byte) 0);
    }
  }

  /** Whether {@code candidate}, as an operator typed it (case and surrounding space ignored), equals {@code expected}. */
  static boolean matches(String expected, String candidate) {
    String normalized = normalize(candidate);
    return normalized != null && MessageDigest.isEqual(expected.getBytes(StandardCharsets.US_ASCII),
      normalized.getBytes(StandardCharsets.US_ASCII));
  }

  /** Whether {@code value} has the form of a code: 16 base32 characters, case and surrounding space ignored. */
  public static boolean isCode(String value) {
    return KeyringProperties.isCode(value);
  }

  private static String normalize(String value) {
    return KeyringProperties.isCode(value) ? value.strip().toUpperCase(Locale.ROOT) : null;
  }

  /** HKDF-SHA-256 (RFC 5869) with an empty salt, which the RFC treats as 32 zero bytes. */
  static byte[] hkdf(byte[] inputKey, byte[] info, int length) {
    if (length < 1 || length > 255 * 32)
      throw new IllegalArgumentException("length");
    byte[] pseudoRandomKey = hmac(new byte[32], inputKey);
    byte[] output = new byte[length];
    byte[] block = new byte[0];
    try {
      int written = 0;
      for (int i = 1; written < length; i++) {
        byte[] message = ByteBuffer.allocate(block.length + info.length + 1).put(block).put(info).put((byte) i).array();
        Arrays.fill(block, (byte) 0);
        block = hmac(pseudoRandomKey, message);
        Arrays.fill(message, (byte) 0);
        int take = Math.min(block.length, length - written);
        System.arraycopy(block, 0, output, written, take);
        written += take;
      }
      return output;
    } finally {
      Arrays.fill(pseudoRandomKey, (byte) 0);
      Arrays.fill(block, (byte) 0);
    }
  }

  private static byte[] hmac(byte[] key, byte[] message) {
    try {
      Mac mac = Mac.getInstance(HMAC);
      mac.init(new SecretKeySpec(key, HMAC));
      return mac.doFinal(message);
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("HMAC-SHA-256 is unavailable", e);
    }
  }

  private static String base32(byte[] bytes) {
    StringBuilder out = new StringBuilder(CODE_LENGTH);
    int buffer = 0;
    int bits = 0;
    for (byte b : bytes) {
      buffer = buffer << 8 | b & 0xff;
      bits += 8;
      while (bits >= 5) {
        out.append(BASE32[buffer >>> bits - 5 & 31]);
        bits -= 5;
      }
    }
    return out.toString();
  }
}
