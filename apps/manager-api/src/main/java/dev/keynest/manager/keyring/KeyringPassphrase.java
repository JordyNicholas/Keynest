package dev.keynest.manager.keyring;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CoderResult;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

/**
 * The keyring backup passphrase (ADR-0026 §5), read from {@code KEYNEST_KEYRING_BACKUP_PASSPHRASE_FILE}, and the
 * keyring unlock secret (ADR-0026 §2), read from {@code KEYNEST_KEYRING_UNLOCK_FILE} or, for a change of secret,
 * {@code KEYNEST_KEYRING_NEW_UNLOCK_FILE}.
 *
 * <p>
 * The file is strict UTF-8. One line break at its end (LF or CRLF), as most editors and {@code echo} add, is not part of
 * the passphrase; nothing else is trimmed or normalized. The passphrase then follows ADR-0012's rules: at least 15
 * Unicode code points, at most 1,024 UTF-16 code units, not only whitespace, and no unpaired surrogate. A symbolic link
 * is followed, as container secrets are often mounted that way. Messages never carry the passphrase or the file's
 * bytes.
 */
final class KeyringPassphrase {

  /** 1,024 UTF-16 code units are at most 3,072 bytes of UTF-8; the rest is room for a line break. */
  static final int MAX_FILE_BYTES = 3074;
  static final int MAX_UTF16_UNITS = 1024;
  static final int MIN_CODE_POINTS = 15;

  /** Which secret a file holds; it names the secret and its setting in messages, never the value. */
  enum Secret {
    BACKUP("keyring backup passphrase", "KEYNEST_KEYRING_BACKUP_PASSPHRASE_FILE"),
    UNLOCK("keyring unlock secret", "KEYNEST_KEYRING_UNLOCK_FILE"),
    NEW_UNLOCK("keyring new unlock secret", "KEYNEST_KEYRING_NEW_UNLOCK_FILE");

    private final String label;
    private final String setting;

    Secret(String label, String setting) {
      this.label = label;
      this.setting = setting;
    }

    String label() {
      return label;
    }

    String setting() {
      return setting;
    }
  }

  private KeyringPassphrase() {
  }

  /** Reads and checks the backup passphrase file. The caller clears the returned characters after use. */
  static char[] read(Path file) {
    return read(file, Secret.BACKUP);
  }

  /** Reads and checks {@code secret}'s file. The caller clears the returned characters after use. */
  static char[] read(Path file, Secret secret) {
    byte[] bytes = readBytes(file, secret);
    try {
      int length = bytes.length;
      if (length > 0 && bytes[length - 1] == '\n') {
        length--;
        if (length > 0 && bytes[length - 1] == '\r')
          length--;
      }
      char[] passphrase = decode(bytes, length, secret);
      try {
        check(passphrase, secret);
      } catch (RuntimeException e) {
        Arrays.fill(passphrase, '\0');
        throw e;
      }
      return passphrase;
    } finally {
      Arrays.fill(bytes, (byte) 0);
    }
  }

  /** ADR-0012's passphrase rules. */
  static void check(char[] passphrase) {
    check(passphrase, Secret.BACKUP);
  }

  /** ADR-0012's passphrase rules, with messages that name {@code secret}. */
  static void check(char[] passphrase, Secret secret) {
    if (passphrase == null || passphrase.length > MAX_UTF16_UNITS
      || Character.codePointCount(passphrase, 0, passphrase.length) < MIN_CODE_POINTS)
      throw refused(secret);
    boolean visible = false;
    for (int i = 0; i < passphrase.length; i++) {
      char value = passphrase[i];
      if (!Character.isWhitespace(value))
        visible = true;
      if (Character.isHighSurrogate(value)) {
        if (++i >= passphrase.length || !Character.isLowSurrogate(passphrase[i]))
          throw refused(secret);
      } else if (Character.isLowSurrogate(value)) {
        throw refused(secret);
      }
    }
    if (!visible)
      throw refused(secret);
  }

  private static byte[] readBytes(Path file, Secret secret) {
    try (InputStream in = Files.newInputStream(file)) {
      byte[] bytes = in.readNBytes(MAX_FILE_BYTES + 1);
      if (bytes.length > MAX_FILE_BYTES) {
        Arrays.fill(bytes, (byte) 0);
        throw refused(secret);
      }
      return bytes;
    } catch (IOException e) {
      throw new IllegalStateException(
        secret.label() + " refused: the file " + secret.setting() + " names cannot be read");
    }
  }

  private static char[] decode(byte[] bytes, int length, Secret secret) {
    // UTF-8 never gives more UTF-16 units than bytes, so a buffer of that size is never grown or copied by the decoder,
    // and clearing it clears every decoded copy.
    CharBuffer chars = CharBuffer.allocate(length);
    try {
      CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT);
      CoderResult result = decoder.decode(ByteBuffer.wrap(bytes, 0, length), chars, true);
      if (!result.isUnderflow())
        throw refused(secret);
      if (!decoder.flush(chars).isUnderflow())
        throw refused(secret);
      chars.flip();
      char[] passphrase = new char[chars.remaining()];
      chars.get(passphrase);
      return passphrase;
    } finally {
      Arrays.fill(chars.array(), '\0');
    }
  }

  private static IllegalStateException refused(Secret secret) {
    return new IllegalStateException(secret.label() + " refused: it must be UTF-8 text of at least 15 "
      + "characters and at most 1,024 UTF-16 code units, not only whitespace (ADR-0012)");
  }
}
