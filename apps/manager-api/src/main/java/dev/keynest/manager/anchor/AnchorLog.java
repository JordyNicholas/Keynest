package dev.keynest.manager.anchor;

import dev.keynest.manager.state.StateDirectory;
import dev.keynest.manager.state.StateDirectoryException;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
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
 * <li>Loading verifies every MAC. An incomplete final frame, which a crash during an append leaves, is cut off. A
 * complete frame with a bad MAC refuses the log as tampered. A log whose key the keyring lacks is an unverifiable
 * log.</li>
 * <li>Appends never rewrite the file. Each call writes its frames and syncs once, so a multi-row write costs one sync
 * per step. A failed append cuts the file back to where it was.</li>
 * <li>{@link #rewrite} replaces a log atomically with one snapshot of its current anchor, under the active master key:
 * compaction and the re-signing a master key rotation needs.</li>
 * </ul>
 *
 * Nothing here logs. Callers hold the vault writer lock around writes; this class does not serialize them.
 */
public final class AnchorLog {

  /** The largest record body; a snapshot of about 380,000 items. */
  static final int MAX_BODY = 32 * 1024 * 1024;
  /** The largest log file read. */
  static final int MAX_FILE = 256 * 1024 * 1024;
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
   * Replays the user's log into their current anchor, or empty when they have none. Cuts off an incomplete final frame
   * and marks the state so the caller can report it. A file the state directory refuses (a link, wrong permissions)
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
    byte[] firstBody = completeBody(buffer);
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
        int start = buffer.position();
        byte[] body = completeBody(buffer);
        if (body == null) {
          cutOff(file, start);
          state.markDiscardedTail();
          break;
        }
        mac = verify(userKey, mac, body, buffer);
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
   * Starts a log for a user who has none, with an empty snapshot under the active master key.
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
   * Returns the new state; {@code state} no longer describes the file.
   */
  public AnchorState rewrite(AnchorState state) {
    requireUsable(state);
    AnchorState next = writeSnapshot(state.userId(), state.lastSequence() + 1, state.items(), state.intents());
    state.markBroken();
    return next;
  }

  /**
   * Replaces the user's log, or starts it, with one snapshot of {@code items} and no intents under the active master
   * key: the first anchor of an existing installation and a confirmed re-anchor (ADR-0025 §4), including for a log that
   * cannot be verified. {@code nextSequence} continues the old log's numbering where it is known.
   */
  public AnchorState replace(UUID userId, long nextSequence, Map<UUID, AnchorItemState> items) {
    return writeSnapshot(userId, nextSequence, items, Map.of());
  }

  /**
   * Appends {@code records} after {@code state}, which describes the file now, and syncs once. On success {@code state}
   * includes them. On failure the file is cut back to where it was and nothing changes; if that fails too, the state is
   * marked broken and the log must be loaded again.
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
      newSize = stateDirectory.append(file, size, frames.toByteArray());
    } catch (StateDirectoryException e) {
      try {
        stateDirectory.truncate(file, size);
      } catch (RuntimeException truncateFailure) {
        state.markBroken();
        e.addSuppressed(truncateFailure);
      }
      throw new AnchorLogException(AnchorLogException.Reason.UNWRITABLE, e);
    }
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
   * was when the frame is incomplete. A length no writer produces is tampering.
   */
  private static byte[] completeBody(ByteBuffer buffer) {
    int start = buffer.position();
    if (buffer.remaining() < LENGTH_BYTES)
      return null;
    int length = buffer.getInt();
    if (length < 1 || length > MAX_BODY)
      throw new AnchorLogException(AnchorLogException.Reason.TAMPERED);
    if (buffer.remaining() < length + MAC) {
      buffer.position(start);
      return null;
    }
    byte[] body = new byte[length];
    buffer.get(body);
    return body;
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

  private void cutOff(Path file, long size) {
    try {
      stateDirectory.truncate(file, size);
    } catch (StateDirectoryException e) {
      throw new AnchorLogException(AnchorLogException.Reason.UNWRITABLE, e);
    }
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
