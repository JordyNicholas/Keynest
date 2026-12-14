package dev.keynest.manager.keyring;

import de.mkammerer.argon2.Argon2Factory;
import dev.keynest.seal.KeynestSeal;
import dev.keynest.seal.SealAuthenticationException;
import dev.keynest.seal.SealFormatException;
import dev.keynest.seal.SealV2Envelope;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Objects;

/**
 * A keyring sealed under a secret: an encrypted keyring backup (ADR-0026 §5, mode {@code backup}) or the keyring file
 * itself with unlock at startup (ADR-0026 §2, mode {@code unlock}). Both use one format; the mode byte, the envelope's
 * key ID and the AAD label differ, so neither file ever opens as the other. Shown here for a backup:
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
 * The plain keyring file's mode byte is 0. An unlocked keyring file has mode 1, the key ID {@code keynest.keyring.unlock}
 * and the AAD label {@code keynest:keyring}. A wrong secret and a damaged file give the same fixed refusal.
 */
final class KeyringBackupFile {

  static final int VERSION = 1;
  static final int MODE_UNLOCK = 1;
  static final int MODE_BACKUP = 2;
  static final String KEY_ID = "keynest.keyring.backup";
  static final String UNLOCK_KEY_ID = "keynest.keyring.unlock";
  static final int MEMORY_KIB = 65536;
  static final int PASSES = 3;
  static final int LANES = 4;
  static final int MAX_MEMORY_KIB = 1024 * 1024;
  static final int MAX_PASSES = 16;
  static final int MAX_LANES = 16;
  static final int SALT_BYTES = 16;
  static final int HEADER_BYTES = 8 + 1 + 1 + 4 + 4 + 4 + SALT_BYTES;
  private static final byte[] MAGIC = "KNKEYRNG".getBytes(StandardCharsets.US_ASCII);
  private static final int AAD_VERSION = 1;
  /** Seal v2 framing around the keyring bytes: version, suite, flags, key ID, extensions, nonce and tag. */
  private static final int ENVELOPE_OVERHEAD = 1 + 2 + 1 + 1 + Math.max(UNLOCK_KEY_ID.length(), KEY_ID.length()) + 2
    + 12 + 16;
  static final int MAX_FILE_BYTES = HEADER_BYTES + ENVELOPE_OVERHEAD + KeyringFile.MAX_FILE_BYTES;

  static final String UNREADABLE = "keyring backup refused: the passphrase is wrong or the backup file is damaged";
  static final String NOT_A_BACKUP = "keyring backup refused: the file is not a Keynest keyring backup of a supported "
    + "version";
  static final String BELOW_FLOOR = "keyring backup refused: its key derivation parameters are outside the accepted "
    + "range";
  static final String UNLOCK_UNREADABLE = "keyring refused: the unlock secret is wrong or the keyring file is damaged";
  static final String NOT_UNLOCK = "keyring refused: the keyring file is not in a supported unlock format version";
  static final String UNLOCK_BELOW_FLOOR = "keyring refused: the keyring file's key derivation parameters are outside "
    + "the accepted range";

  /** What tells the two uses apart: the mode byte, the envelope's key ID, the AAD label and the fixed refusals. */
  record Kind(int mode, String keyId, String aadLabel, String unreadable, String notThisKind, String belowFloor) {
  }

  /** A keyring backup (ADR-0026 §5). */
  static final Kind BACKUP = new Kind(MODE_BACKUP, KEY_ID, "keynest:keyring-backup", UNREADABLE, NOT_A_BACKUP,
    BELOW_FLOOR);

  /** The keyring file with unlock at startup (ADR-0026 §2). */
  static final Kind UNLOCK = new Kind(MODE_UNLOCK, UNLOCK_KEY_ID, "keynest:keyring", UNLOCK_UNREADABLE, NOT_UNLOCK,
    UNLOCK_BELOW_FLOOR);

  /**
   * A key derived from a secret, with the parameters and salt it was derived with: the header of every file sealed with
   * it. Unlock at startup keeps one for the life of the process, so the keyring can be written again after the secret is
   * cleared (ADR-0026 §2). {@link #destroy()} clears the key.
   */
  static final class DerivedKey {
    private final byte[] key;
    private final int memoryKiB;
    private final int passes;
    private final int lanes;
    private final byte[] salt;

    private DerivedKey(byte[] key, int memoryKiB, int passes, int lanes, byte[] salt) {
      this.key = key;
      this.memoryKiB = memoryKiB;
      this.passes = passes;
      this.lanes = lanes;
      this.salt = salt.clone();
    }

    /** Whether {@code header} holds exactly these parameters and this salt. */
    private boolean derivedFor(int memoryKiB, int passes, int lanes, byte[] salt) {
      return this.memoryKiB == memoryKiB && this.passes == passes && this.lanes == lanes
        && MessageDigest.isEqual(this.salt, salt);
    }

    void destroy() {
      Arrays.fill(key, (byte) 0);
    }
  }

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
  private final Kind kind;

  /** The backup format. */
  KeyringBackupFile(KeynestSeal seal, KeyDerivation kdf) {
    this(seal, kdf, BACKUP);
  }

  KeyringBackupFile(KeynestSeal seal, KeyDerivation kdf, Kind kind) {
    this.seal = Objects.requireNonNull(seal, "seal");
    this.kdf = Objects.requireNonNull(kdf, "kdf");
    this.kind = Objects.requireNonNull(kind, "kind");
  }

  Kind kind() {
    return kind;
  }

  /** The file of {@code keyring} under {@code passphrase}, which the caller has checked and clears; a fresh salt. */
  byte[] encode(KeyringFile keyring, char[] passphrase, SecureRandom random) {
    DerivedKey key = derive(passphrase, random);
    try {
      return encode(keyring, key);
    } finally {
      key.destroy();
    }
  }

  /**
   * Opens a file. Every refusal is an {@link IllegalStateException} with one of this kind's fixed messages; the caller
   * destroys the returned keyring.
   */
  KeyringFile decode(byte[] file, char[] passphrase) {
    DerivedKey key = derive(file, passphrase);
    try {
      return decode(file, key);
    } finally {
      key.destroy();
    }
  }

  /** A key for a new file: a fresh salt and the parameters new files are written with. */
  DerivedKey derive(char[] passphrase, SecureRandom random) {
    byte[] salt = new byte[SALT_BYTES];
    random.nextBytes(salt);
    return new DerivedKey(requireKey(kdf.derive(passphrase, salt, MEMORY_KIB, PASSES, LANES)), MEMORY_KIB, PASSES,
      LANES, salt);
  }

  /** The key {@code file} was sealed with, if {@code passphrase} is right: its header's parameters and salt. */
  DerivedKey derive(byte[] file, char[] passphrase) {
    Header header = parse(file);
    return new DerivedKey(
      requireKey(kdf.derive(passphrase, header.salt(), header.memoryKiB(), header.passes(), header.lanes())),
      header.memoryKiB(), header.passes(), header.lanes(), header.salt());
  }

  /** {@code keyring} sealed with {@code key}, under a fresh nonce; the header repeats the key's parameters and salt. */
  byte[] encode(KeyringFile keyring, DerivedKey key) {
    byte[] header = header(VERSION, kind.mode(), key.memoryKiB, key.passes, key.lanes, key.salt);
    byte[] plaintext = keyring.encode();
    byte[] envelope = null;
    try {
      envelope = seal.sealV2(plaintext, key.key, kind.keyId(), aad(kind, header)).toBytes();
      byte[] file = Arrays.copyOf(header, header.length + envelope.length);
      System.arraycopy(envelope, 0, file, header.length, envelope.length);
      return file;
    } finally {
      clear(plaintext, envelope);
    }
  }

  /** Opens {@code file} with {@code key}; a header that names other parameters or another salt gives the fixed refusal. */
  KeyringFile decode(byte[] file, DerivedKey key) {
    Header parsed = parse(file);
    if (!key.derivedFor(parsed.memoryKiB(), parsed.passes(), parsed.lanes(), parsed.salt()))
      throw new IllegalStateException(kind.unreadable());
    byte[] header = Arrays.copyOf(file, HEADER_BYTES);
    SealV2Envelope envelope;
    try {
      envelope = SealV2Envelope.fromBytes(Arrays.copyOfRange(file, HEADER_BYTES, file.length));
    } catch (SealFormatException e) {
      throw new IllegalStateException(kind.unreadable());
    }
    if (!kind.keyId().equals(envelope.keyId()))
      throw new IllegalStateException(kind.unreadable());
    byte[] plaintext = null;
    try {
      plaintext = seal.openV2(envelope, key.key, aad(kind, header));
      return KeyringFile.decode(plaintext);
    } catch (SealAuthenticationException | KeyringFileException e) {
      throw new IllegalStateException(kind.unreadable());
    } finally {
      clear(plaintext);
    }
  }

  private record Header(int memoryKiB, int passes, int lanes, byte[] salt) {
  }

  /** Checks the size, magic, version, mode and KDF range before any key derivation. */
  private Header parse(byte[] file) {
    Objects.requireNonNull(file, "file");
    if (file.length > MAX_FILE_BYTES)
      throw new IllegalStateException(kind.unreadable());
    if (file.length < HEADER_BYTES || !Arrays.equals(file, 0, MAGIC.length, MAGIC, 0, MAGIC.length)
      || file[MAGIC.length] != VERSION || file[MAGIC.length + 1] != kind.mode())
      throw new IllegalStateException(kind.notThisKind());
    ByteBuffer in = ByteBuffer.wrap(file).position(MAGIC.length + 2);
    int memoryKiB = in.getInt();
    int passes = in.getInt();
    int lanes = in.getInt();
    if (memoryKiB < MEMORY_KIB || memoryKiB > MAX_MEMORY_KIB || passes < PASSES || passes > MAX_PASSES || lanes < LANES
      || lanes > MAX_LANES)
      throw new IllegalStateException(kind.belowFloor());
    byte[] salt = new byte[SALT_BYTES];
    in.get(salt);
    return new Header(memoryKiB, passes, lanes, salt);
  }

  /** The mode byte of a file that starts with the keyring magic, or -1. */
  static int mode(byte[] file) {
    if (file == null || file.length < MAGIC.length + 2 || !Arrays.equals(file, 0, MAGIC.length, MAGIC, 0, MAGIC.length))
      return -1;
    return file[MAGIC.length + 1];
  }

  static byte[] header(int version, int mode, int memoryKiB, int passes, int lanes, byte[] salt) {
    return ByteBuffer.allocate(HEADER_BYTES).put(MAGIC).put((byte) version).put((byte) mode).putInt(memoryKiB)
      .putInt(passes).putInt(lanes).put(salt).array();
  }

  /** The backup's caller AAD. */
  static byte[] aad(byte[] header) {
    return aad(BACKUP, header);
  }

  /** The caller AAD: the kind's label, an AAD version and every header byte after the magic. */
  static byte[] aad(Kind kind, byte[] header) {
    byte[] label = kind.aadLabel().getBytes(StandardCharsets.US_ASCII);
    return ByteBuffer.allocate(label.length + 1 + HEADER_BYTES - MAGIC.length).put(label).put((byte) AAD_VERSION)
      .put(header, MAGIC.length, HEADER_BYTES - MAGIC.length).array();
  }

  private byte[] requireKey(byte[] key) {
    if (key == null || key.length != MasterKey.KEY_LENGTH) {
      clear(key);
      throw new IllegalStateException(
        (kind == BACKUP ? "keyring backup" : "keyring") + " refused: the key derivation " + "returned no 32-byte key");
    }
    return key;
  }

  private static void clear(byte[]... buffers) {
    for (byte[] buffer : buffers)
      if (buffer != null)
        Arrays.fill(buffer, (byte) 0);
  }
}
