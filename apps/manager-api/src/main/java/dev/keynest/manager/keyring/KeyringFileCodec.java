package dev.keynest.manager.keyring;

import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Objects;

/**
 * How the keyring file is stored (ADR-0026 §2): in the default mode as plain bytes protected by file permissions, or,
 * with unlock at startup ({@code keynest.keyring.unlock=passphrase}), sealed under a key derived from the operator's
 * unlock secret.
 *
 * <p>
 * In unlock mode the secret is used for one key derivation and then cleared: from the existing file's salt when the file
 * is first read, or from a fresh salt when the first write creates the file. The derived key, its parameters and its
 * salt are kept until {@link #close()}, so the running API can write the keyring again (a scheduled rotation) without
 * the secret. Each write uses a fresh nonce under that key.
 *
 * <p>
 * A file in the other mode is refused with a fixed message that says which setting to change; it is never converted.
 * Changing the secret or the mode is the {@code unlock-change} code action ({@link KeyringUnlockChange}).
 */
final class KeyringFileCodec implements AutoCloseable {

  /** The setting {@code keynest.keyring.unlock}. */
  enum Mode {
    /** The default mode: the plain keyring file. */
    NONE("none"),
    /** Unlock at startup with a secret. */
    PASSPHRASE("passphrase");

    private final String id;

    Mode(String id) {
      this.id = id;
    }

    /** The value of {@code keynest.keyring.unlock}, and the scope an unlock change's code binds. */
    String id() {
      return id;
    }
  }

  static final String LOCKED_FILE = "keyring refused: the keyring file is locked with an unlock secret; set "
    + "keynest.keyring.unlock=passphrase and KEYNEST_KEYRING_UNLOCK_FILE";
  static final String PLAIN_FILE = "keyring refused: keynest.keyring.unlock=passphrase is set, but the keyring file is "
    + "in the default mode; lock it with keynest.keyring.unlock-change, or set keynest.keyring.unlock=none";
  static final String BACKUP_FILE = "keyring refused: the keyring file is a keyring backup; restore it with "
    + "keynest.keyring.restore instead";

  static final String CLOSED = "keyring refused: the keyring file codec is closed";

  private static final KeyringFileCodec PLAIN = new KeyringFileCodec(Mode.NONE, null, null, null);

  private final Mode mode;
  private final KeyringBackupFile format;
  private final SecureRandom random;
  private final Object lock = new Object();
  private boolean closed;
  private char[] secret;
  private KeyringBackupFile.DerivedKey key;

  private KeyringFileCodec(Mode mode, KeyringBackupFile format, char[] secret, SecureRandom random) {
    this.mode = mode;
    this.format = format;
    this.secret = secret;
    this.random = random;
  }

  /** The default mode. Closing it does nothing. */
  static KeyringFileCodec plain() {
    return PLAIN;
  }

  /**
   * Unlock at startup with {@code secret}, which the caller has checked against ADR-0012's rules. The codec takes the
   * array and clears it after its one key derivation, or on {@link #close()}.
   */
  static KeyringFileCodec passphrase(KeyringBackupFile format, char[] secret, SecureRandom random) {
    Objects.requireNonNull(format, "format");
    Objects.requireNonNull(secret, "secret");
    Objects.requireNonNull(random, "random");
    if (format.kind() != KeyringBackupFile.UNLOCK)
      throw new IllegalArgumentException("the unlock format is needed");
    return new KeyringFileCodec(Mode.PASSPHRASE, format, secret, random);
  }

  Mode mode() {
    return mode;
  }

  /**
   * Reads the keyring file's bytes. A plain file that does not parse is a {@link KeyringFileException}; a file in the
   * other mode, a wrong secret and a damaged sealed file are {@link IllegalStateException}s with fixed messages.
   */
  KeyringFile decode(byte[] file) {
    Objects.requireNonNull(file, "file");
    int fileMode = KeyringBackupFile.mode(file);
    if (fileMode == KeyringBackupFile.MODE_BACKUP)
      throw new IllegalStateException(BACKUP_FILE);
    if (fileMode == KeyringBackupFile.MODE_UNLOCK) {
      if (mode != Mode.PASSPHRASE)
        throw new IllegalStateException(LOCKED_FILE);
      synchronized (lock) {
        requireOpen();
        if (key != null)
          return format.decode(file, key);
        requireSecret();
        try {
          key = format.derive(file, secret);
        } finally {
          clearSecret();
        }
        try {
          return format.decode(file, key);
        } catch (RuntimeException e) {
          // A key that did not open the file is never kept for a later write.
          key.destroy();
          key = null;
          throw e;
        }
      }
    }
    if (mode == Mode.PASSPHRASE && fileMode == KeyringFile.MODE_PLAIN)
      throw new IllegalStateException(PLAIN_FILE);
    return KeyringFile.decode(file);
  }

  /** The bytes to write for {@code keyring} in this codec's mode. */
  byte[] encode(KeyringFile keyring) {
    Objects.requireNonNull(keyring, "keyring");
    if (mode == Mode.NONE)
      return keyring.encode();
    synchronized (lock) {
      requireOpen();
      if (key == null) {
        requireSecret();
        try {
          key = format.derive(secret, random);
        } finally {
          clearSecret();
        }
      }
      return format.encode(keyring, key);
    }
  }

  private void requireOpen() {
    if (closed)
      throw new IllegalStateException(CLOSED);
  }

  private void requireSecret() {
    if (secret == null)
      throw new IllegalStateException("keyring refused: the unlock secret was already used for another keyring file");
  }

  private void clearSecret() {
    if (secret != null) {
      Arrays.fill(secret, '\0');
      secret = null;
    }
  }

  /** Clears the secret and the derived key, on a best-effort basis. */
  @Override
  public void close() {
    if (mode == Mode.NONE)
      return;
    synchronized (lock) {
      closed = true;
      clearSecret();
      if (key != null) {
        key.destroy();
        key = null;
      }
    }
  }
}
