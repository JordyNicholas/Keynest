package dev.keynest.manager.anchor;

import dev.keynest.manager.state.StateDirectory;
import dev.keynest.manager.state.StateDirectoryException;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;

/**
 * The per-user anchor logs in the state directory, {@code anchor/users/<userId>.log} (ADR-0025 §2).
 *
 * <p>
 * A log file is a header followed by length-framed records:
 *
 * <pre>
 * file   = "KNANCHOR" || formatVersion (1, = 1) || frame+
 * frame  = bodyLength (4, big-endian) || body || mac (32)
 * mac    = HMAC-SHA-256(userKey, previousMac || bodyLength || body)
 * </pre>
 *
 * The first frame's previous MAC is 32 zero bytes, and its body is a snapshot that names the master key the user key
 * derives from ({@link AnchorKeys}). Sequence numbers rise by one from record to record, across compaction too.
 *
 * <ul>
 * <li>Loading verifies every MAC and never writes. An incomplete final frame, or one whose own bytes end in zeros with
 * nothing after it, which a crash during an append leaves, is ignored and reported; the next append cuts it off. A
 * final record changed only by zeros at the end of the file therefore reads as torn, as a cut log would. Any other
 * complete frame with a bad MAC, or a length or kind that no writer produces, refuses the log as tampered. A log whose
 * key the keyring lacks is an unverifiable log.</li>
 * <li>Only the first frame is a snapshot. Appends never rewrite the file. Each call writes its frames and syncs once, so
 * a multi-row write costs one sync per step. A failed append marks the state broken, so the log is read again.</li>
 * <li>{@link #rewrite} replaces a log atomically with one snapshot of its current anchor, under the active master key:
 * compaction and the re-signing a master key rotation needs ({@link #resignAll} at startup).</li>
 * <li>{@link #namedKeys} reads which master key each log names, for the keyring's check before retirement.</li>
 * </ul>
 *
 * Nothing here logs. Callers hold the vault writer lock around writes; this class does not serialize them.
 */
public final class AnchorLog {

  /** The largest record body; a snapshot of about 380,000 items. */
  static final int MAX_BODY = 32 * 1024 * 1024;
  /** The largest log file read; compaction keeps logs far below it. */
  static final int MAX_FILE = 64 * 1024 * 1024;
  static final String DIRECTORY = "anchor";
  static final String USERS = "users";
  static final String SUFFIX = ".log";
  private static final byte[] MAGIC = "KNANCHOR".getBytes(StandardCharsets.US_ASCII);
  private static final byte FORMAT_VERSION = 1;
  static final int HEADER_LENGTH = MAGIC.length + 1;
  private static final int LENGTH_BYTES = 4;
  private static final int MAC = AnchorKeys.MAC_LENGTH;

  private final StateDirectory stateDirectory;
  private final AnchorMasterKeys masterKeys;

  public AnchorLog(StateDirectory stateDirectory, AnchorMasterKeys masterKeys) {
    this.stateDirectory = Objects.requireNonNull(stateDirectory, "stateDirectory");
    this.masterKeys = Objects.requireNonNull(masterKeys, "masterKeys");
  }

  /** The users that have a log, in file name order. Files that are not logs are ignored. */
  public List<UUID> users() {
    return stateDirectory.fileNames(usersDirectory()).stream().filter(name -> name.endsWith(SUFFIX))
      .map(name -> parseUserId(name.substring(0, name.length() - SUFFIX.length()))).flatMap(Optional::stream).toList();
  }

  /** True when the user has a log file. */
  public boolean exists(UUID userId) {
    return stateDirectory.fileNames(usersDirectory()).contains(fileName(userId));
  }

  /**
   * Replays the user's log into their current anchor, or empty when they have none. An incomplete or zero-ended final
   * frame, which a crash during an append leaves, is ignored and marked so the caller can report it; the file is left as
   * it is, and the next append cuts it off. Loading never writes. A file the state directory refuses (a link, wrong permissions)
   * throws its {@link StateDirectoryException}.
   *
   * @throws AnchorLogException {@code TAMPERED}, {@code UNVERIFIABLE} or {@code MALFORMED} when the log cannot be trusted
   */
  public Optional<AnchorState> load(UUID userId) {
    Path file = file(userId);
    byte[] bytes = stateDirectory.read(file, MAX_FILE);
    if (bytes == null)
      return Optional.empty();
    if (bytes.length < HEADER_LENGTH || !Arrays.equals(bytes, 0, MAGIC.length, MAGIC, 0, MAGIC.length)
      || bytes[MAGIC.length] != FORMAT_VERSION)
      throw malformed();
    ByteBuffer buffer = ByteBuffer.wrap(bytes, HEADER_LENGTH, bytes.length - HEADER_LENGTH);
    byte[] firstBody = completeBody(buffer, true);
    if (firstBody == null)
      throw malformed();
    AnchorRecordCodec.Decoded first = AnchorRecordCodec.decode(firstBody);
    if (!(first.record() instanceof AnchorRecord.Snapshot snapshot))
      throw malformed();
    byte[] userKey = userKey(snapshot.masterKeyId(), userId);
    try {
      byte[] mac = verify(userKey, new byte[MAC], firstBody, buffer);
      AnchorState state = new AnchorState(userId, first.sequence(), snapshot, mac, buffer.position());
      while (buffer.hasRemaining()) {
        int frameStart = buffer.position();
        byte[] body;
        try {
          body = completeBody(buffer, false);
          if (body != null)
            mac = verify(userKey, mac, body, buffer);
        } catch (AnchorLogException e) {
          if (e.reason() != AnchorLogException.Reason.TAMPERED || !zeroFilledFrom(bytes, frameStart))
            throw e;
          body = null;
        }
        if (body == null) {
          state.markDiscardedTail(bytes.length);
          break;
        }
        AnchorRecordCodec.Decoded decoded = AnchorRecordCodec.decode(body);
        if (decoded.sequence() != state.lastSequence() + 1)
          throw malformed();
        List<AnchorRecord> one = List.of(decoded.record());
        state.check(one);
        state.apply(one, decoded.sequence(), mac, buffer.position());
      }
      return Optional.of(state);
    } finally {
      Arrays.fill(userKey, (byte) 0);
    }
  }

  /**
   * Starts a log for a user who has none, with an empty snapshot under the active master key. The existence check and
   * the write are not one step: callers hold the vault writer lock, as for every write.
   *
   * @throws AnchorLogException {@code UNWRITABLE} when the user already has a log or the file cannot be written
   */
  public AnchorState create(UUID userId) {
    if (exists(userId))
      throw new AnchorLogException(AnchorLogException.Reason.UNWRITABLE);
    return writeSnapshot(userId, 0, Map.of(), Map.of());
  }

  /**
   * Replaces the user's log atomically with one snapshot of {@code state} under the active master key, continuing its
   * sequence: compaction, and re-signing after a master key rotation (ADR-0025 §2). Unresolved intents are kept.
   * Returns the new state. {@code state} is marked broken first, so after a failure the log is loaded again.
   */
  public AnchorState rewrite(AnchorState state) {
    return rewrite(state, Map.of());
  }

  /**
   * {@link #rewrite(AnchorState)} with {@code committed}, changes whose commit happened but whose {@code commit} record
   * could not be appended, recorded in the snapshot: compaction writes the anchor the process holds (ADR-0025 §2). A
   * committed change resolves its pending record, which must intend that same change; one with no pending record left
   * (its {@code commit} reached the file) must already be the anchored state. Other pending records are kept. Refuses
   * before writing anything when a change does not fit.
   *
   * @throws AnchorLogException {@code MALFORMED} when a committed change does not fit {@code state}, {@code UNWRITABLE}
   *                            when the replacement fails
   */
  public AnchorState rewrite(AnchorState state, Map<UUID, AnchorChange> committed) {
    requireUsable(state);
    Map<UUID, AnchorItemState> items = new HashMap<>(state.items());
    Map<UUID, AnchorChange> intents = new HashMap<>(state.intents());
    for (Map.Entry<UUID, AnchorChange> change : committed.entrySet()) {
      UUID id = change.getKey();
      AnchorChange intent = intents.remove(id);
      AnchorItemState anchored = items.get(id);
      AnchorItemState next = change.getValue().next().orElse(null);
      if (intent == null ? !Objects.equals(anchored, next) : !intent.equals(change.getValue()))
        throw malformed();
      if (next == null)
        items.remove(id);
      else
        items.put(id, next);
    }
    // Whether or not the replacement lands, the old state may no longer describe the file.
    state.markBroken();
    return writeSnapshot(state.userId(), state.lastSequence() + 1, items, intents);
  }

  /**
   * Replaces the user's log, or starts it, with one snapshot of {@code items} and no intents under the active master
   * key: the first anchor of an existing installation and a confirmed re-anchor (ADR-0025 §4), including for a log that
   * cannot be verified. {@code nextSequence} continues the old log's numbering where it is known.
   *
   * <p>
   * ADR-0025 §4 says a re-anchor appends a snapshot. A snapshot replaces the whole anchor, so the records before it no
   * longer count either way; replacing the file gives the same anchor, also works when the old log cannot be verified,
   * and keeps one code path. The records it drops were already refused by the start that issued the code.
   */
  public AnchorState replace(UUID userId, long nextSequence, Map<UUID, AnchorItemState> items) {
    if (nextSequence < 0)
      throw new AnchorLogException(AnchorLogException.Reason.MALFORMED);
    return writeSnapshot(userId, nextSequence, items, Map.of());
  }

  /** The confirmation codes of re-anchoring and the first anchor (ADR-0025 §4), under this log's keys and directory. */
  public AnchorConfirmation confirmation() {
    return new AnchorConfirmation(stateDirectory, masterKeys);
  }

  /**
   * The SHA-256 of the user's log file as it is, for a log that cannot be verified: what a confirmation code binds
   * instead of its position. Reads, never writes.
   *
   * @throws AnchorLogException {@code MALFORMED} when the user has no log
   */
  public byte[] fileDigest(UUID userId) {
    byte[] bytes = stateDirectory.read(file(userId), MAX_FILE);
    if (bytes == null)
      throw malformed();
    try {
      return MessageDigest.getInstance("SHA-256").digest(bytes);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is unavailable", e);
    }
  }

  /**
   * The master key each user's log names, read from its first record without checking its MAC: what the keyring's check
   * before retirement keeps (ADR-0026 §3, step 4). The answer only ever keeps a key in use, so an unchecked read is
   * enough: a planted file can at most delay a key's retirement, and startup refuses it when the anchor verifies it.
   * Fails closed: a log the state directory refuses ({@link StateDirectoryException}) or whose first record cannot be
   * read ({@code MALFORMED} or {@code TAMPERED}) throws, as {@link #load} would, so that no key loses its bytes while an unreadable log may
   * still name it.
   */
  public Map<UUID, String> namedKeys() {
    Map<UUID, String> named = new TreeMap<>();
    for (UUID user : users()) {
      byte[] bytes = stateDirectory.read(file(user), MAX_FILE);
      if (bytes == null)
        continue;
      if (bytes.length < HEADER_LENGTH || !Arrays.equals(bytes, 0, MAGIC.length, MAGIC, 0, MAGIC.length)
        || bytes[MAGIC.length] != FORMAT_VERSION)
        throw malformed();
      byte[] body = completeBody(ByteBuffer.wrap(bytes, HEADER_LENGTH, bytes.length - HEADER_LENGTH), true);
      if (body == null || !(AnchorRecordCodec.decode(body).record() instanceof AnchorRecord.Snapshot snapshot))
        throw malformed();
      named.put(user, snapshot.masterKeyId());
    }
    return named;
  }

  /** The ID of the master key new snapshots are signed under: the keyring's active key. */
  public String activeKeyId() {
    return masterKeys.activeKeyId();
  }

  /**
   * Re-signs every log that names another master key than the active one: each is loaded, which verifies it under the
   * key it names, and replaced with one snapshot of the same anchor under the active key ({@link #rewrite}), pending
   * records included (ADR-0025 §2, ADR-0026 §3 step 3). Only for a process that holds no anchor state, so at startup
   * before the anchor loads: a running anchor re-signs through its own state. A log that cannot be loaded or replaced is
   * left as it is and counted; startup reports it when the anchor reads it. A log whose first record cannot be read
   * throws, as {@link #namedKeys} does.
   */
  public Resigned resignAll() {
    String active = masterKeys.activeKeyId();
    int resigned = 0;
    int left = 0;
    for (Map.Entry<UUID, String> named : namedKeys().entrySet()) {
      if (active.equals(named.getValue()))
        continue;
      try {
        Optional<AnchorState> state = load(named.getKey());
        if (state.isEmpty())
          continue;
        rewrite(state.get());
        resigned++;
      } catch (AnchorLogException | StateDirectoryException e) {
        left++;
      }
    }
    return new Resigned(resigned, left);
  }

  /**
   * What re-signing after a master key rotation did, in numbers of user logs.
   *
   * @param resigned logs now under the active master key
   * @param left     logs still under another key: they could not be read again or replaced, or their user's writes
   *                 kept the lock; the key they name stays in use until a later rotation or start re-signs them
   */
  public record Resigned(int resigned, int left) {
  }

  /**
   * Appends {@code records} after {@code state}, which describes the file now, and syncs once. On success {@code state}
   * includes them, and an incomplete final frame seen at load is cut off first. A refusal before anything is written
   * ({@code MALFORMED}, {@code UNVERIFIABLE}) changes nothing. A failed write marks the state broken: the log must be
   * loaded again, which shows whether the records reached the file.
   *
   * @throws AnchorLogException {@code MALFORMED} when the records do not follow from {@code state}, {@code UNVERIFIABLE}
   *                            when the keyring lacks the log's key, {@code UNWRITABLE} when the append fails
   */
  public void append(AnchorState state, List<AnchorRecord> records) {
    requireUsable(state);
    if (records.isEmpty())
      return;
    state.check(records);
    byte[] userKey = userKey(state.masterKeyId(), state.userId());
    byte[] mac = state.lastMac();
    long sequence = state.lastSequence();
    ByteArrayOutputStream frames = new ByteArrayOutputStream();
    try {
      for (AnchorRecord record : records) {
        sequence++;
        byte[] body = AnchorRecordCodec.encode(sequence, record);
        mac = frame(frames, userKey, mac, body);
      }
    } finally {
      Arrays.fill(userKey, (byte) 0);
    }
    Path file = file(state.userId());
    long size = state.fileSize();
    long newSize;
    try {
      if (state.discardedTail() && state.loadedFileSize() > size)
        stateDirectory.truncate(file, state.loadedFileSize(), size);
      newSize = stateDirectory.append(file, size, frames.toByteArray());
    } catch (StateDirectoryException e) {
      // Bytes may or may not have reached the file, and another writer may have changed it: read it again.
      state.markBroken();
      throw new AnchorLogException(AnchorLogException.Reason.UNWRITABLE, e);
    }
    state.tailCut();
    state.apply(records, sequence, mac, newSize);
  }

  private AnchorState writeSnapshot(UUID userId, long sequence, Map<UUID, AnchorItemState> items,
    Map<UUID, AnchorChange> intents) {
    String keyId = masterKeys.activeKeyId();
    AnchorRecord.Snapshot snapshot = new AnchorRecord.Snapshot(keyId, items, intents);
    byte[] body = AnchorRecordCodec.encode(sequence, snapshot);
    byte[] userKey = userKey(keyId, userId);
    ByteArrayOutputStream content = new ByteArrayOutputStream();
    content.writeBytes(MAGIC);
    content.write(FORMAT_VERSION);
    byte[] mac;
    try {
      mac = frame(content, userKey, new byte[MAC], body);
    } finally {
      Arrays.fill(userKey, (byte) 0);
    }
    byte[] bytes = content.toByteArray();
    try {
      stateDirectory.writeAtomically(file(userId), bytes);
    } catch (StateDirectoryException e) {
      throw new AnchorLogException(AnchorLogException.Reason.UNWRITABLE, e);
    }
    return new AnchorState(userId, sequence, snapshot, mac, bytes.length);
  }

  private static byte[] frame(ByteArrayOutputStream out, byte[] userKey, byte[] previousMac, byte[] body) {
    byte[] length = ByteBuffer.allocate(LENGTH_BYTES).putInt(body.length).array();
    byte[] mac = AnchorKeys.hmac(userKey, previousMac, length, body);
    out.writeBytes(length);
    out.writeBytes(body);
    out.writeBytes(mac);
    return mac;
  }

  /**
   * Reads the next frame's body, leaving the buffer at its MAC, or returns {@code null} and leaves the buffer where it
   * was when the frame is incomplete or the rest of the file is zero bytes. A length no writer produces, or one that
   * does not fit the record's kind, is tampering: it would otherwise hide the records after it as a torn tail.
   */
  private static byte[] completeBody(ByteBuffer buffer, boolean first) {
    int start = buffer.position();
    if (allZero(buffer) || buffer.remaining() < LENGTH_BYTES)
      return null;
    int length = buffer.getInt();
    if (length < 2 || length > MAX_BODY)
      throw new AnchorLogException(AnchorLogException.Reason.TAMPERED);
    // The kind byte follows the version byte. Only the first frame is a snapshot, whose length varies; every other kind
    // has a fixed length. A length that does not fit is not a torn write.
    if (buffer.remaining() >= 2) {
      byte kind = buffer.get(buffer.position() + 1);
      if ((!first && AnchorRecordCodec.isSnapshot(kind)) || !AnchorRecordCodec.lengthFits(kind, length))
        throw new AnchorLogException(AnchorLogException.Reason.TAMPERED);
    }
    if (buffer.remaining() < length + MAC) {
      buffer.position(start);
      return null;
    }
    byte[] body = new byte[length];
    buffer.get(body);
    return body;
  }

  /**
   * Whether a frame that failed its checks is a torn write: a crash on some file systems leaves the end of an append as
   * zeros, from any byte on. It is when the file is zero from this frame's kind byte to its end, or when the frame is
   * complete in the file and every byte after some point inside it is zero. Either way the frame holds the file's last
   * non-zero byte, so no record after it is ignored; ignoring it is no more than cutting the log there.
   */
  static boolean zeroFilledFrom(byte[] bytes, int frameStart) {
    int lastNonZero = bytes.length - 1;
    while (lastNonZero >= frameStart && bytes[lastNonZero] == 0)
      lastNonZero--;
    if (lastNonZero < frameStart + LENGTH_BYTES + 1)
      return true;
    int length = ByteBuffer.wrap(bytes, frameStart, LENGTH_BYTES).getInt();
    byte kind = bytes[frameStart + LENGTH_BYTES + 1];
    // A torn write leaves the length and kind a writer wrote (never a snapshot after the first frame); others were changed.
    if (length < 2 || length > MAX_BODY || AnchorRecordCodec.isSnapshot(kind)
      || !AnchorRecordCodec.lengthFits(kind, length))
      return false;
    long frameEnd = (long) frameStart + LENGTH_BYTES + length + MAC;
    // At least the frame's last byte must be zero: a complete frame whose own bytes end non-zero was changed, not torn.
    return frameEnd <= bytes.length && lastNonZero < frameEnd - 1;
  }

  /** True when every remaining byte is zero: a crash on some file systems leaves such a tail. */
  private static boolean allZero(ByteBuffer buffer) {
    if (!buffer.hasRemaining())
      return false;
    for (int i = buffer.position(); i < buffer.limit(); i++)
      if (buffer.get(i) != 0)
        return false;
    return true;
  }

  /** Checks the MAC that follows {@code body} and returns it. */
  private static byte[] verify(byte[] userKey, byte[] previousMac, byte[] body, ByteBuffer buffer) {
    byte[] stored = new byte[MAC];
    buffer.get(stored);
    byte[] length = ByteBuffer.allocate(LENGTH_BYTES).putInt(body.length).array();
    byte[] expected = AnchorKeys.hmac(userKey, previousMac, length, body);
    if (!MessageDigest.isEqual(stored, expected))
      throw new AnchorLogException(AnchorLogException.Reason.TAMPERED);
    return expected;
  }

  private byte[] userKey(String masterKeyId, UUID userId) {
    byte[] masterKey = masterKeys.keyCopy(masterKeyId)
      .orElseThrow(() -> new AnchorLogException(AnchorLogException.Reason.UNVERIFIABLE));
    try {
      return AnchorKeys.userKey(masterKey, userId);
    } finally {
      Arrays.fill(masterKey, (byte) 0);
    }
  }

  private static void requireUsable(AnchorState state) {
    if (state.broken())
      throw new AnchorLogException(AnchorLogException.Reason.UNWRITABLE);
  }

  private Path usersDirectory() {
    return stateDirectory.subdirectory(stateDirectory.subdirectory(DIRECTORY), USERS);
  }

  private Path file(UUID userId) {
    return usersDirectory().resolve(fileName(userId));
  }

  static String fileName(UUID userId) {
    return userId + SUFFIX;
  }

  private static Optional<UUID> parseUserId(String name) {
    try {
      UUID userId = UUID.fromString(name);
      return userId.toString().equals(name) ? Optional.of(userId) : Optional.empty();
    } catch (IllegalArgumentException e) {
      return Optional.empty();
    }
  }

  private static AnchorLogException malformed() {
    return new AnchorLogException(AnchorLogException.Reason.MALFORMED);
  }
}
