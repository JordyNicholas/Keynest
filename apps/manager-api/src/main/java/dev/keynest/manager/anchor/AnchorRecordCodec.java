package dev.keynest.manager.anchor;

import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * The binary encoding of one anchor record's body (ADR-0025 §2). Every integer is big-endian.
 *
 * <pre>
 * body     = version (1, = 1) || kind (1) || sequence (8) || payload
 * snapshot = keyIdLength (1) || keyId (ASCII) || itemCount (4) || item* || intentCount (4) || intent*
 * item     = itemId (16) || state
 * intent   = itemId (16) || 0x01 || state     (a new state)
 *          | itemId (16) || 0x00              (a removal)
 * pending  = itemId (16) || state
 * delete, commit, abort = itemId (16)
 * state    = generation (8) || envelopeDigest (32) || detailsDigest (32)
 * </pre>
 *
 * Items and intents are in strictly increasing item ID order, so one state has one encoding. Decoding refuses anything
 * else, including trailing bytes.
 */
final class AnchorRecordCodec {

  static final byte VERSION = 1;
  private static final byte SNAPSHOT = 1;
  private static final byte PENDING = 2;
  private static final byte DELETE = 3;
  private static final byte COMMIT = 4;
  private static final byte ABORT = 5;
  private static final int ID = 16;
  private static final int STATE = 8 + 2 * AnchorItemState.DIGEST_LENGTH;
  private static final int HEADER = 1 + 1 + 8;
  /** A master key ID as ADR-0026 part 1 defines it; kept here so the anchor does not depend on the keyring. */
  private static final Pattern MASTER_KEY_ID = Pattern.compile("mk:[0-9a-f]{32}");

  /** A decoded record with the sequence number its body carries. */
  record Decoded(long sequence, AnchorRecord record) {
  }

  private AnchorRecordCodec() {
  }

  static byte[] encode(long sequence, AnchorRecord record) {
    if (sequence < 0)
      throw new IllegalArgumentException("negative sequence");
    return switch (record) {
      case AnchorRecord.Snapshot snapshot -> encodeSnapshot(sequence, snapshot);
      case AnchorRecord.Pending pending ->
        header(ID + STATE, PENDING, sequence).put(id(pending.itemId())).put(state(pending.next())).array();
      case AnchorRecord.Delete delete -> header(ID, DELETE, sequence).put(id(delete.itemId())).array();
      case AnchorRecord.Commit commit -> header(ID, COMMIT, sequence).put(id(commit.itemId())).array();
      case AnchorRecord.Abort abort -> header(ID, ABORT, sequence).put(id(abort.itemId())).array();
    };
  }

  private static byte[] encodeSnapshot(long sequence, AnchorRecord.Snapshot snapshot) {
    byte[] keyId = keyId(snapshot.masterKeyId());
    int intentBytes = 0;
    for (AnchorChange change : snapshot.intents().values())
      intentBytes += ID + 1 + (change.removes() ? 0 : STATE);
    long size = 1L + keyId.length + 4 + (long) snapshot.items().size() * (ID + STATE) + 4 + intentBytes;
    if (size > AnchorLog.MAX_BODY - HEADER)
      throw new IllegalArgumentException("snapshot too large");
    ByteBuffer buffer = header((int) size, SNAPSHOT, sequence);
    buffer.put((byte) keyId.length).put(keyId).putInt(snapshot.items().size());
    snapshot.items().forEach((itemId, state) -> buffer.put(id(itemId)).put(state(state)));
    buffer.putInt(snapshot.intents().size());
    snapshot.intents().forEach((itemId, change) -> {
      buffer.put(id(itemId));
      if (change.removes())
        buffer.put((byte) 0);
      else
        buffer.put((byte) 1).put(state(change.next().orElseThrow()));
    });
    return buffer.array();
  }

  /**
   * Whether a frame of {@code length} bytes can hold a body of {@code kind}: the fixed sizes, or at least an empty
   * snapshot. Lets a reader tell a changed length from a torn write before the body is complete.
   */
  static boolean lengthFits(byte kind, int length) {
    return switch (kind) {
      case SNAPSHOT -> length >= HEADER + 1 + 3 + 32 + 4 + 4;
      case PENDING -> length == HEADER + ID + STATE;
      case DELETE, COMMIT, ABORT -> length == HEADER + ID;
      default -> false;
    };
  }

  static boolean isSnapshot(byte kind) {
    return kind == SNAPSHOT;
  }

  /** Decodes a body. Throws {@link AnchorLogException} with {@code MALFORMED} for anything but a canonical body. */
  static Decoded decode(byte[] body) {
    try {
      ByteBuffer buffer = ByteBuffer.wrap(body);
      if (buffer.get() != VERSION)
        throw malformed();
      byte kind = buffer.get();
      long sequence = buffer.getLong();
      if (sequence < 0)
        throw malformed();
      AnchorRecord record = switch (kind) {
        case SNAPSHOT -> decodeSnapshot(buffer);
        case PENDING -> new AnchorRecord.Pending(readId(buffer), readState(buffer));
        case DELETE -> new AnchorRecord.Delete(readId(buffer));
        case COMMIT -> new AnchorRecord.Commit(readId(buffer));
        case ABORT -> new AnchorRecord.Abort(readId(buffer));
        default -> throw malformed();
      };
      if (buffer.hasRemaining())
        throw malformed();
      return new Decoded(sequence, record);
    } catch (BufferUnderflowException | IllegalArgumentException e) {
      throw new AnchorLogException(AnchorLogException.Reason.MALFORMED, e);
    }
  }

  private static AnchorRecord.Snapshot decodeSnapshot(ByteBuffer buffer) {
    int keyIdLength = Byte.toUnsignedInt(buffer.get());
    byte[] keyIdBytes = new byte[keyIdLength];
    buffer.get(keyIdBytes);
    String keyId = new String(keyIdBytes, StandardCharsets.US_ASCII);
    if (!MASTER_KEY_ID.matcher(keyId).matches())
      throw malformed();
    Map<UUID, AnchorItemState> items = new TreeMap<>();
    int itemCount = count(buffer, ID + STATE);
    UUID previous = null;
    for (int i = 0; i < itemCount; i++) {
      UUID itemId = readId(buffer);
      previous = increasing(previous, itemId);
      items.put(itemId, readState(buffer));
    }
    Map<UUID, AnchorChange> intents = new TreeMap<>();
    int intentCount = count(buffer, ID + 1);
    previous = null;
    for (int i = 0; i < intentCount; i++) {
      UUID itemId = readId(buffer);
      previous = increasing(previous, itemId);
      byte flag = buffer.get();
      if (flag == 0)
        intents.put(itemId, AnchorChange.removal());
      else if (flag == 1)
        intents.put(itemId, AnchorChange.to(readState(buffer)));
      else
        throw malformed();
    }
    return new AnchorRecord.Snapshot(keyId, items, intents);
  }

  private static int count(ByteBuffer buffer, int minimumEntrySize) {
    int count = buffer.getInt();
    if (count < 0 || (long) count * minimumEntrySize > buffer.remaining())
      throw malformed();
    return count;
  }

  private static UUID increasing(UUID previous, UUID next) {
    if (previous != null && previous.compareTo(next) >= 0)
      throw malformed();
    return next;
  }

  private static ByteBuffer header(int payloadSize, byte kind, long sequence) {
    return ByteBuffer.allocate(HEADER + payloadSize).put(VERSION).put(kind).putLong(sequence);
  }

  private static byte[] keyId(String masterKeyId) {
    if (!MASTER_KEY_ID.matcher(masterKeyId).matches())
      throw new IllegalArgumentException("not a master key ID");
    return masterKeyId.getBytes(StandardCharsets.US_ASCII);
  }

  private static byte[] id(UUID id) {
    return ByteBuffer.allocate(ID).putLong(id.getMostSignificantBits()).putLong(id.getLeastSignificantBits()).array();
  }

  private static byte[] state(AnchorItemState state) {
    return ByteBuffer.allocate(STATE).putLong(state.generation()).put(state.envelopeDigestForEncoding())
      .put(state.detailsDigestForEncoding()).array();
  }

  private static UUID readId(ByteBuffer buffer) {
    return new UUID(buffer.getLong(), buffer.getLong());
  }

  private static AnchorItemState readState(ByteBuffer buffer) {
    long generation = buffer.getLong();
    byte[] envelope = new byte[AnchorItemState.DIGEST_LENGTH];
    byte[] details = new byte[AnchorItemState.DIGEST_LENGTH];
    buffer.get(envelope).get(details);
    return new AnchorItemState(generation, envelope, details);
  }

  private static AnchorLogException malformed() {
    return new AnchorLogException(AnchorLogException.Reason.MALFORMED);
  }
}
