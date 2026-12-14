package dev.keynest.manager.keyring;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.BufferUnderflowException;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * The keyring file {@code keyring/keyring.v1} in its default, unencrypted mode (ADR-0026 §2).
 *
 * <pre>
 * magic        8   "KNKEYRNG"
 * version      1   2 (version 1 files, which lack {@code since}, are still read)
 * mode         1   0 (default mode: plain, protected by file permissions)
 * epoch        16  random; renewed by an unlock change or a restore
 * counter      8   non-negative operation counter, big-endian
 * lastBackup   8   epoch milliseconds of the last confirmed backup, or -1
 * keyCount     2   1 to 64, big-endian
 * per key:
 *   idLength   1   1 to 255
 *   id         n   UTF-8 key ID
 *   state      1   {@link MasterKeyState} code
 *   flags      1   bit 0: demo key; other bits zero
 *   createdAt  8   epoch milliseconds, big-endian
 *   since      8   epoch milliseconds the key entered its state, big-endian (version 2 only; createdAt in version 1)
 *   keyLength  1   32, or 0 for a retired key whose bytes were removed
 *   key        n   key bytes
 * checksum     32  SHA-256 of every byte before it
 * </pre>
 *
 * <p>
 * Parsing is strict: no trailing bytes, no unknown flags or states, and the keyring rules hold. Exactly one pending and
 * one active key; at most one legacy key; unique IDs; every key other than the legacy key has an {@code mk:} ID; the
 * legacy ID is 1 to 255 bytes of UTF-8 without NUL and without a keyring prefix; only a legacy or retired key may carry
 * the demo mark.
 */
public final class KeyringFile {

  public static final String DIRECTORY = "keyring";
  public static final String FILE_NAME = "keyring.v1";
  static final int MAX_FILE_BYTES = 64 * 1024;
  static final int EPOCH_BYTES = 16;
  static final int VERSION = 2;
  static final int VERSION_1 = 1;
  static final int MODE_PLAIN = 0;
  static final int MAX_KEYS = 64;
  private static final byte[] MAGIC = "KNKEYRNG".getBytes(StandardCharsets.US_ASCII);
  private static final int FLAG_DEMO = 1;
  /** ADR-0026 §3: a retiring key the compromise procedure replaced. A build without the procedure refuses the file. */
  private static final int FLAG_COMPROMISED = 2;
  private static final int CHECKSUM_BYTES = 32;

  private final byte[] epoch;
  private final long counter;
  private final Instant lastBackup;
  private final List<MasterKey> keys;

  KeyringFile(byte[] epoch, long counter, Instant lastBackup, List<MasterKey> keys) {
    if (epoch.length != EPOCH_BYTES)
      throw new IllegalArgumentException("epoch must be 16 bytes");
    this.epoch = epoch.clone();
    this.counter = counter;
    this.lastBackup = lastBackup;
    this.keys = List.copyOf(keys);
    validate(this.keys);
  }

  /**
   * A new keyring: an active and a pending master key and, when given, the imported legacy key (ADR-0026 §2 and §4).
   */
  static KeyringFile generate(SecureRandom random, Instant now, LegacyImport legacy) {
    List<MasterKey> keys = new ArrayList<>(3);
    keys.add(newMasterKey(random, MasterKeyState.ACTIVE, now, now));
    keys.add(newMasterKey(random, MasterKeyState.PENDING, now, now));
    if (legacy != null)
      keys.add(new MasterKey(legacy.keyId(), MasterKeyState.LEGACY, legacy.demo(), now, legacy.key()));
    byte[] epoch = new byte[EPOCH_BYTES];
    random.nextBytes(epoch);
    return new KeyringFile(epoch, 0, null, keys);
  }

  private static MasterKey newMasterKey(SecureRandom random, MasterKeyState state, Instant now, Instant since) {
    byte[] id = new byte[KeyringKeyIds.ID_BYTES];
    random.nextBytes(id);
    byte[] key = new byte[MasterKey.KEY_LENGTH];
    random.nextBytes(key);
    try {
      return new MasterKey(KeyringKeyIds.masterKeyId(id), state, false, now, since, key);
    } finally {
      Arrays.fill(key, (byte) 0);
    }
  }

  /** The legacy key to import at creation. The caller clears its own copy of {@code key}. */
  record LegacyImport(String keyId, byte[] key, boolean demo) {
    LegacyImport {
      Objects.requireNonNull(keyId, "keyId");
      Objects.requireNonNull(key, "key");
    }
  }

  public byte[] epoch() {
    return epoch.clone();
  }

  public long counter() {
    return counter;
  }

  public Optional<Instant> lastBackup() {
    return Optional.ofNullable(lastBackup);
  }

  public List<MasterKey> keys() {
    return keys;
  }

  public MasterKey active() {
    return only(MasterKeyState.ACTIVE).orElseThrow();
  }

  public MasterKey pending() {
    return only(MasterKeyState.PENDING).orElseThrow();
  }

  public Optional<MasterKey> legacy() {
    return only(MasterKeyState.LEGACY);
  }

  /** True when any key, in any state, carries the demo mark. */
  public boolean containsDemoKey() {
    return keys.stream().anyMatch(MasterKey::demo);
  }

  /**
   * Whether a confirmed backup of the state directory holds the pending key: the backup was confirmed after the pending
   * key was generated (ADR-0026 §3). A confirmation at the same instant does not count, so a doubt asks for the
   * acknowledgement. A rotation that activates a key no confirmed backup holds needs that acknowledgement.
   */
  public boolean pendingKeyBackedUp() {
    return lastBackup != null && lastBackup.isAfter(pending().since());
  }

  /**
   * ADR-0026 §3: activates the pending key, moves the active key to {@code retiring}, generates the next pending key
   * and counts the operation. The epoch stays. This object is left as it was; the caller destroys it.
   */
  KeyringFile rotated(SecureRandom random, Instant now) {
    List<MasterKey> next = new ArrayList<>(keys.size() + 1);
    for (MasterKey key : keys) {
      next.add(switch (key.state()) {
        case PENDING -> key.inState(MasterKeyState.ACTIVE, now);
        case ACTIVE -> key.inState(MasterKeyState.RETIRING, now);
        default -> key.inState(key.state(), key.since());
      });
    }
    // The new pending key is dated after the last confirmed backup even if the clock went back since, so that backup
    // never counts as holding it.
    Instant pendingSince = lastBackup != null && !now.isAfter(lastBackup) ? lastBackup.plusMillis(1) : now;
    next.add(newMasterKey(random, MasterKeyState.PENDING, now, pendingSince));
    return copyWith(counter + 1, lastBackup, next);
  }

  /**
   * ADR-0026 §3, the compromise procedure: every key in use (active, pending and retiring) becomes {@code retiring},
   * marked compromised, and fresh active and pending keys are generated; the pending key is never reused, because the
   * procedure assumes the keyring file leaked. The operation is counted and the epoch stays. A marked key loses its bytes
   * as soon as the check before retirement passes. This object is left as it was; the caller destroys it.
   */
  KeyringFile afterCompromise(SecureRandom random, Instant now) {
    List<MasterKey> next = new ArrayList<>(keys.size() + 2);
    for (MasterKey key : keys) {
      next.add(switch (key.state()) {
        case ACTIVE, PENDING -> key.compromisedRetiring(now);
        case RETIRING -> key.compromisedRetiring(key.since());
        default -> key.inState(key.state(), key.since());
      });
    }
    Instant pendingSince = lastBackup != null && !now.isAfter(lastBackup) ? lastBackup.plusMillis(1) : now;
    next.add(newMasterKey(random, MasterKeyState.ACTIVE, now, now));
    next.add(newMasterKey(random, MasterKeyState.PENDING, now, pendingSince));
    return copyWith(counter + 1, lastBackup, next);
  }

  /** Records a confirmed backup of the state directory at {@code now} and counts the operation (ADR-0026 §3). */
  KeyringFile backupConfirmed(Instant now) {
    return copyWith(counter + 1, now, keys.stream().map(key -> key.inState(key.state(), key.since())).toList());
  }

  /**
   * The same keyring with the operation counted: an operation that changes the database rather than the keys, such as
   * a data key rotation by code (ADR-0026 §3). The caller destroys this object.
   */
  KeyringFile counted() {
    return copyWith(counter + 1, lastBackup, keys.stream().map(key -> key.inState(key.state(), key.since())).toList());
  }

  /**
   * ADR-0026 §2, an unlock change: the same keys under a new epoch, with the operation counted, so every code issued
   * before the change stops matching. The caller destroys this object.
   */
  KeyringFile unlockChanged(SecureRandom random) {
    byte[] next = new byte[EPOCH_BYTES];
    random.nextBytes(next);
    List<MasterKey> copies = keys.stream().map(key -> key.inState(key.state(), key.since())).toList();
    try {
      return new KeyringFile(next, counter + 1, lastBackup, copies);
    } catch (RuntimeException e) {
      copies.forEach(MasterKey::destroy);
      throw e;
    }
  }

  /**
   * The same keyring with {@code keys} in place of its keys: a housekeeping change (retirement, removal of retired key
   * bytes), which counts no operation. The caller destroys this object; {@code keys} must be fresh copies.
   */
  KeyringFile withKeys(List<MasterKey> keys) {
    return copyWith(counter, lastBackup, keys);
  }

  private KeyringFile copyWith(long counter, Instant lastBackup, List<MasterKey> keys) {
    try {
      return new KeyringFile(epoch, counter, lastBackup, keys);
    } catch (RuntimeException e) {
      keys.forEach(MasterKey::destroy);
      throw e;
    }
  }

  private Optional<MasterKey> only(MasterKeyState state) {
    return keys.stream().filter(key -> key.state() == state).findFirst();
  }

  /** Clears every key's bytes held by this object, on a best-effort basis. */
  void destroy() {
    keys.forEach(MasterKey::destroy);
  }

  /** The file bytes, checksum included. */
  byte[] encode() {
    // Sized for the largest file so it never regrows and leaves copies behind; cleared below.
    ClearableOutput out = new ClearableOutput(MAX_FILE_BYTES);
    out.writeBytes(MAGIC);
    out.write(VERSION);
    out.write(MODE_PLAIN);
    out.writeBytes(epoch);
    out.writeBytes(ByteBuffer.allocate(Long.BYTES).putLong(counter).array());
    out
      .writeBytes(ByteBuffer.allocate(Long.BYTES).putLong(lastBackup == null ? -1 : lastBackup.toEpochMilli()).array());
    out.writeBytes(ByteBuffer.allocate(Short.BYTES).putShort((short) keys.size()).array());
    for (MasterKey key : keys) {
      byte[] id = key.id().getBytes(StandardCharsets.UTF_8);
      out.write(id.length);
      out.writeBytes(id);
      out.write(key.state().code());
      out.write((key.demo() ? FLAG_DEMO : 0) | (key.compromised() ? FLAG_COMPROMISED : 0));
      out.writeBytes(ByteBuffer.allocate(Long.BYTES).putLong(key.createdAt().toEpochMilli()).array());
      out.writeBytes(ByteBuffer.allocate(Long.BYTES).putLong(key.since().toEpochMilli()).array());
      byte[] bytes = key.keyBytesForEncoding();
      out.write(bytes == null ? 0 : bytes.length);
      if (bytes != null)
        out.writeBytes(bytes);
    }
    byte[] body = out.toByteArray();
    byte[] file = Arrays.copyOf(body, body.length + CHECKSUM_BYTES);
    System.arraycopy(sha256(body, body.length), 0, file, body.length, CHECKSUM_BYTES);
    Arrays.fill(body, (byte) 0);
    out.clear();
    return file;
  }

  /** A byte stream whose buffer can be cleared, for the key bytes {@link #encode()} writes into it. */
  private static final class ClearableOutput extends ByteArrayOutputStream {
    ClearableOutput(int size) {
      super(size);
    }

    void clear() {
      Arrays.fill(buf, (byte) 0);
      reset();
    }
  }

  /** Parses and checks the file bytes. Every refusal is a {@link KeyringFileException} with a fixed message. */
  static KeyringFile decode(byte[] file) {
    Objects.requireNonNull(file, "file");
    if (file.length > MAX_FILE_BYTES || file.length < MAGIC.length + 2 + CHECKSUM_BYTES)
      throw new KeyringFileException(file.length > MAX_FILE_BYTES
        ? KeyringFileException.Reason.MALFORMED
        : KeyringFileException.Reason.NOT_A_KEYRING);
    int version = file[MAGIC.length];
    if (!Arrays.equals(file, 0, MAGIC.length, MAGIC, 0, MAGIC.length) || version != VERSION && version != VERSION_1
      || file[MAGIC.length + 1] != MODE_PLAIN)
      throw new KeyringFileException(KeyringFileException.Reason.NOT_A_KEYRING);
    int bodyLength = file.length - CHECKSUM_BYTES;
    byte[] expected = sha256(file, bodyLength);
    if (!MessageDigest.isEqual(expected, Arrays.copyOfRange(file, bodyLength, file.length)))
      throw new KeyringFileException(KeyringFileException.Reason.BAD_CHECKSUM);

    ByteBuffer in = ByteBuffer.wrap(file, 0, bodyLength).position(MAGIC.length + 2);
    List<MasterKey> keys = new ArrayList<>();
    boolean decoded = false;
    try {
      byte[] epoch = new byte[EPOCH_BYTES];
      in.get(epoch);
      long counter = in.getLong();
      long backupMillis = in.getLong();
      if (counter < 0 || backupMillis < -1)
        throw new KeyringFileException(KeyringFileException.Reason.MALFORMED);
      int count = Short.toUnsignedInt(in.getShort());
      if (count < 1 || count > MAX_KEYS)
        throw new KeyringFileException(KeyringFileException.Reason.MALFORMED);
      for (int i = 0; i < count; i++)
        keys.add(readKey(in, version));
      if (in.hasRemaining())
        throw new KeyringFileException(KeyringFileException.Reason.MALFORMED);
      KeyringFile keyring;
      try {
        keyring = new KeyringFile(epoch, counter, backupMillis == -1 ? null : Instant.ofEpochMilli(backupMillis), keys);
      } catch (IllegalArgumentException e) {
        throw new KeyringFileException(KeyringFileException.Reason.INVALID);
      }
      decoded = true;
      return keyring;
    } catch (BufferUnderflowException e) {
      throw new KeyringFileException(KeyringFileException.Reason.MALFORMED);
    } finally {
      if (!decoded)
        keys.forEach(MasterKey::destroy);
    }
  }

  private static MasterKey readKey(ByteBuffer in, int version) {
    int idLength = Byte.toUnsignedInt(in.get());
    if (idLength == 0)
      throw new KeyringFileException(KeyringFileException.Reason.MALFORMED);
    byte[] idBytes = new byte[idLength];
    in.get(idBytes);
    String id = strictUtf8(idBytes);
    MasterKeyState state = MasterKeyState.fromCode(Byte.toUnsignedInt(in.get()));
    int flags = Byte.toUnsignedInt(in.get());
    long createdMillis = in.getLong();
    long sinceMillis = version == VERSION_1 ? createdMillis : in.getLong();
    int keyLength = Byte.toUnsignedInt(in.get());
    // Format version 1 predates the compromise mark: no version 1 writer sets it.
    int allowedFlags = version == VERSION_1 ? FLAG_DEMO : FLAG_DEMO | FLAG_COMPROMISED;
    if (state == null || (flags & ~allowedFlags) != 0 || keyLength != 0 && keyLength != MasterKey.KEY_LENGTH)
      throw new KeyringFileException(KeyringFileException.Reason.MALFORMED);
    byte[] key = null;
    if (keyLength > 0) {
      key = new byte[keyLength];
      in.get(key);
    }
    try {
      return new MasterKey(id, state, (flags & FLAG_DEMO) != 0, Instant.ofEpochMilli(createdMillis),
        Instant.ofEpochMilli(sinceMillis), key, (flags & FLAG_COMPROMISED) != 0);
    } finally {
      if (key != null)
        Arrays.fill(key, (byte) 0);
    }
  }

  private static String strictUtf8(byte[] bytes) {
    try {
      return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
    } catch (CharacterCodingException e) {
      throw new KeyringFileException(KeyringFileException.Reason.MALFORMED);
    }
  }

  /** True for a legacy key ID that the keyring can hold: 1 to 255 bytes of UTF-8, no NUL, no keyring prefix. */
  static boolean validLegacyKeyId(String keyId) {
    if (keyId == null || keyId.isEmpty() || keyId.indexOf('\0') >= 0 || KeyringKeyIds.collidesWithKeyringPrefix(keyId))
      return false;
    try {
      int length = StandardCharsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT).encode(CharBuffer.wrap(keyId)).remaining();
      return length <= 255;
    } catch (CharacterCodingException e) {
      return false;
    }
  }

  private static void validate(List<MasterKey> keys) {
    if (keys.isEmpty() || keys.size() > MAX_KEYS)
      throw new IllegalArgumentException("key count");
    Set<String> ids = new HashSet<>();
    int pending = 0;
    int active = 0;
    int legacy = 0;
    for (MasterKey key : keys) {
      if (!ids.add(key.id()))
        throw new IllegalArgumentException("duplicate key ID");
      switch (key.state()) {
        case PENDING -> pending++;
        case ACTIVE -> active++;
        case LEGACY -> legacy++;
        default -> {
          // Retiring and retired keys may repeat.
        }
      }
      boolean validId = switch (key.state()) {
        case LEGACY -> validLegacyKeyId(key.id());
        // A retired key may be the former legacy key, so its ID may be either kind.
        case RETIRED -> KeyringKeyIds.isMasterKeyId(key.id()) || validLegacyKeyId(key.id());
        default -> KeyringKeyIds.isMasterKeyId(key.id());
      };
      if (!validId)
        throw new IllegalArgumentException("key ID");
      if (key.demo() && key.state() != MasterKeyState.LEGACY && key.state() != MasterKeyState.RETIRED)
        throw new IllegalArgumentException("demo mark");
      if (!key.hasKeyBytes() && key.state() != MasterKeyState.RETIRED)
        throw new IllegalArgumentException("key bytes");
      if (key.compromised() && (key.state() != MasterKeyState.RETIRING || !key.hasKeyBytes()))
        throw new IllegalArgumentException("compromise mark");
    }
    if (pending != 1 || active != 1 || legacy > 1)
      throw new IllegalArgumentException("key states");
  }

  private static byte[] sha256(byte[] bytes, int length) {
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      digest.update(bytes, 0, length);
      return digest.digest();
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is unavailable", e);
    }
  }
}
