package dev.keynest.manager.keyring;

import de.mkammerer.argon2.Argon2Factory;
import dev.keynest.seal.KeynestSeal;
import dev.keynest.seal.SealAuthenticationException;
import dev.keynest.seal.SealFormatException;
import dev.keynest.seal.SealV2Envelope;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Objects;

/**
 * An encrypted keyring backup (ADR-0026 §5), in the unlock file format of ADR-0026 §2 with mode {@code backup}.
 *
 * <pre>
 * magic      8   "KNKEYRNG"
 * version    1   1 (the backup format version)
 * mode       1   2 (backup)
 * memoryKiB  4   Argon2id memory, big-endian
 * passes     4   Argon2id passes, big-endian
 * lanes      4   Argon2id lanes, big-endian
 * salt       16  random
 * envelope   n   Seal v2, suite 0x0001, key ID "keynest.keyring.backup", of the keyring file bytes
 * </pre>
 *
 * The caller AAD binds the header:
 *
 * <pre>
 * "keynest:keyring-backup" || 0x01 || version (1) || mode (1) || memoryKiB (4) || passes (4) || lanes (4) || salt (16)
 * </pre>
 *
 * The key is Argon2id v1.3 with a 32-byte output; written with ADR-0012 profile 1 (64 MiB, 3 passes, 4 lanes). A file
 * below that floor, or above the ceiling that bounds a start's memory and time, is refused before any key derivation.
 * The keyring file's mode byte is 0, so neither file opens as the other. A wrong passphrase and a damaged file give the
 * same fixed refusal.
 */
final class KeyringBackupFile {

  static final int VERSION = 1;
  static final int MODE_BACKUP = 2;
  static final String KEY_ID = "keynest.keyring.backup";
  static final int MEMORY_KIB = 65536;
  static final int PASSES = 3;
  static final int LANES = 4;
  static final int MAX_MEMORY_KIB = 1024 * 1024;
  static final int MAX_PASSES = 16;
  static final int MAX_LANES = 16;
  static final int SALT_BYTES = 16;
  static final int HEADER_BYTES = 8 + 1 + 1 + 4 + 4 + 4 + SALT_BYTES;
  private static final byte[] MAGIC = "KNKEYRNG".getBytes(StandardCharsets.US_ASCII);
  private static final byte[] AAD_LABEL = "keynest:keyring-backup".getBytes(StandardCharsets.US_ASCII);
  private static final int AAD_VERSION = 1;
  /** Seal v2 framing around the keyring bytes: version, suite, flags, key ID, extensions, nonce and tag. */
  private static final int ENVELOPE_OVERHEAD = 1 + 2 + 1 + 1 + KEY_ID.length() + 2 + 12 + 16;
  static final int MAX_FILE_BYTES = HEADER_BYTES + ENVELOPE_OVERHEAD + KeyringFile.MAX_FILE_BYTES;

  static final String UNREADABLE = "keyring backup refused: the passphrase is wrong or the backup file is damaged";
  static final String NOT_A_BACKUP = "keyring backup refused: the file is not a Keynest keyring backup of a supported "
    + "version";
  static final String BELOW_FLOOR = "keyring backup refused: its key derivation parameters are outside the accepted "
    + "range";

  /** Argon2id v1.3 with a 32-byte output; replaced in unit tests so they stay fast. */
  @FunctionalInterface
  interface KeyDerivation {
    byte[] derive(char[] passphrase, byte[] salt, int memoryKiB, int passes, int lanes);
  }

  static final KeyDerivation ARGON2ID = (passphrase, salt, memoryKiB, passes, lanes) -> Argon2Factory
    .createAdvanced(Argon2Factory.Argon2Types.ARGON2id, SALT_BYTES, 32)
    .rawHash(passes, memoryKiB, lanes, passphrase, StandardCharsets.UTF_8, salt);

  private final KeynestSeal seal;
  private final KeyDerivation kdf;

  KeyringBackupFile(KeynestSeal seal, KeyDerivation kdf) {
    this.seal = Objects.requireNonNull(seal, "seal");
    this.kdf = Objects.requireNonNull(kdf, "kdf");
  }

  /** The backup file of {@code keyring} under {@code passphrase}, which the caller has checked and clears. */
  byte[] encode(KeyringFile keyring, char[] passphrase, SecureRandom random) {
    byte[] salt = new byte[SALT_BYTES];
    random.nextBytes(salt);
    byte[] header = header(VERSION, MODE_BACKUP, MEMORY_KIB, PASSES, LANES, salt);
    byte[] plaintext = keyring.encode();
    byte[] key = kdf.derive(passphrase, salt, MEMORY_KIB, PASSES, LANES);
    byte[] envelope = null;
    try {
      requireKey(key);
      envelope = seal.sealV2(plaintext, key, KEY_ID, aad(header)).toBytes();
      byte[] file = Arrays.copyOf(header, header.length + envelope.length);
      System.arraycopy(envelope, 0, file, header.length, envelope.length);
      return file;
    } finally {
      clear(plaintext, key, envelope);
    }
  }

  /**
   * Opens a backup file. Every refusal is an {@link IllegalStateException} with one of the fixed messages above; the
   * caller destroys the returned keyring.
   */
  KeyringFile decode(byte[] file, char[] passphrase) {
    Objects.requireNonNull(file, "file");
    if (file.length > MAX_FILE_BYTES)
      throw new IllegalStateException(UNREADABLE);
    if (file.length < HEADER_BYTES || !Arrays.equals(file, 0, MAGIC.length, MAGIC, 0, MAGIC.length)
      || file[MAGIC.length] != VERSION || file[MAGIC.length + 1] != MODE_BACKUP)
      throw new IllegalStateException(NOT_A_BACKUP);
    ByteBuffer in = ByteBuffer.wrap(file).position(MAGIC.length + 2);
    int memoryKiB = in.getInt();
    int passes = in.getInt();
    int lanes = in.getInt();
    if (memoryKiB < MEMORY_KIB || memoryKiB > MAX_MEMORY_KIB || passes < PASSES || passes > MAX_PASSES || lanes < LANES
      || lanes > MAX_LANES)
      throw new IllegalStateException(BELOW_FLOOR);
    byte[] salt = new byte[SALT_BYTES];
    in.get(salt);
    byte[] header = Arrays.copyOf(file, HEADER_BYTES);
    SealV2Envelope envelope;
    try {
      envelope = SealV2Envelope.fromBytes(Arrays.copyOfRange(file, HEADER_BYTES, file.length));
    } catch (SealFormatException e) {
      throw new IllegalStateException(UNREADABLE);
    }
    if (!KEY_ID.equals(envelope.keyId()))
      throw new IllegalStateException(UNREADABLE);
    byte[] key = kdf.derive(passphrase, salt, memoryKiB, passes, lanes);
    byte[] plaintext = null;
    try {
      requireKey(key);
      plaintext = seal.openV2(envelope, key, aad(header));
      return KeyringFile.decode(plaintext);
    } catch (SealAuthenticationException | KeyringFileException e) {
      throw new IllegalStateException(UNREADABLE);
    } finally {
      clear(key, plaintext);
    }
  }

  static byte[] header(int version, int mode, int memoryKiB, int passes, int lanes, byte[] salt) {
    return ByteBuffer.allocate(HEADER_BYTES).put(MAGIC).put((byte) version).put((byte) mode).putInt(memoryKiB)
      .putInt(passes).putInt(lanes).put(salt).array();
  }

  /** The caller AAD: the label, an AAD version and every header byte after the magic. */
  static byte[] aad(byte[] header) {
    return ByteBuffer.allocate(AAD_LABEL.length + 1 + HEADER_BYTES - MAGIC.length).put(AAD_LABEL)
      .put((byte) AAD_VERSION).put(header, MAGIC.length, HEADER_BYTES - MAGIC.length).array();
  }

  private static void requireKey(byte[] key) {
    if (key == null || key.length != MasterKey.KEY_LENGTH)
      throw new IllegalStateException("keyring backup refused: the key derivation returned no 32-byte key");
  }

  private static void clear(byte[]... buffers) {
    for (byte[] buffer : buffers)
      if (buffer != null)
        Arrays.fill(buffer, (byte) 0);
  }
}
