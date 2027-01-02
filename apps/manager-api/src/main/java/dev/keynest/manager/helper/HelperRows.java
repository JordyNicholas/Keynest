package dev.keynest.manager.helper;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;

/** The rows behind agent runs (ADR-0047 §5), each with what its seal is bound to. None prints its content. */
final class HelperRows {
  private HelperRows() {
  }

  record Helper(UUID id, UUID owner, byte[] sealed, long version, Instant createdAt) {
    static final byte[] BOUND = {};

    @Override
    public String toString() {
      return "HelperRow[" + id + "]";
    }
  }

  enum SessionKind {
    CODE, SESSION
  }

  record Session(UUID helper, UUID owner, SessionKind kind, byte[] digest, byte[] sealed, long version,
    Instant startedAt, Instant expiresAt, Instant lastSeenAt) {
    /** The kind, the digest and both times, in seconds. */
    byte[] bound() {
      return bound(kind, digest, startedAt, expiresAt);
    }

    static byte[] bound(SessionKind kind, byte[] digest, Instant startedAt, Instant expiresAt) {
      return ByteBuffer.allocate(1 + Secrets.DIGEST_BYTES + 2 * Long.BYTES).put((byte) kind.ordinal()).put(digest)
        .putLong(startedAt.getEpochSecond()).putLong(expiresAt.getEpochSecond()).array();
    }

    @Override
    public String toString() {
      return "HelperSessionRow[redacted]";
    }
  }

  enum TaskState {
    NEW, ALLOWED, CHANGED
  }

  record Task(UUID id, UUID owner, UUID helper, TaskState state, byte[] sealed, long version, Instant reportedAt,
    Instant allowedAt) {
    /** The helper and the state, so that a task never moves to another helper and never becomes allowed by an edit. */
    byte[] bound() {
      return bound(helper, state);
    }

    static byte[] bound(UUID helper, TaskState state) {
      byte[] name = state.name().getBytes(StandardCharsets.US_ASCII);
      return ByteBuffer.allocate(16 + name.length).putLong(helper.getMostSignificantBits())
        .putLong(helper.getLeastSignificantBits()).put(name).array();
    }

    @Override
    public String toString() {
      return "TaskRow[" + id + "]";
    }
  }

  record Ask(UUID connection, UUID owner, byte[] sealed, long version, Instant allowedAt, Instant expiresAt) {
    byte[] bound() {
      return bound(allowedAt, expiresAt);
    }

    static byte[] bound(Instant allowedAt, Instant expiresAt) {
      return ByteBuffer.allocate(2 * Long.BYTES).putLong(allowedAt.getEpochSecond()).putLong(expiresAt.getEpochSecond())
        .array();
    }

    @Override
    public String toString() {
      return "AskRow[" + connection + "]";
    }
  }
}
