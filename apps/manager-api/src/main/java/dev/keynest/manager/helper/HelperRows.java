package dev.keynest.manager.helper;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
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

  enum RunState {
    ASKED, WAITING, APPROVED, RUNNING, FINISHED, NOT_STARTED, DECLINED, EXPIRED, WITHDRAWN, UNKNOWN;

    boolean open() {
      return ordinal() <= RUNNING.ordinal();
    }

    /** Nothing was handed over yet, so the run can still be taken back. */
    boolean waits() {
      return ordinal() < RUNNING.ordinal();
    }
  }

  /** {@code endsAt} is when an open state is over by itself; an ended run has {@code endedAt} instead. */
  record Run(UUID id, UUID owner, UUID connection, UUID helper, UUID task, RunState state, byte[] sealed, long version,
    Instant askedAt, Instant endsAt, Instant approvedAt, Instant releasedAt, Instant endedAt) {
    /** Everything but the row's own counter, which the seal binds beside it: no state or time can be edited. */
    byte[] bound() {
      byte[] name = state.name().getBytes(StandardCharsets.US_ASCII);
      ByteBuffer bound = ByteBuffer.allocate(3 * 16 + 5 * Long.BYTES + name.length);
      for (UUID one : List.of(connection, helper, task))
        bound.putLong(one.getMostSignificantBits()).putLong(one.getLeastSignificantBits());
      for (Instant time : new Instant[]{askedAt, endsAt, approvedAt, releasedAt, endedAt})
        bound.putLong(time == null ? Long.MIN_VALUE : time.getEpochSecond() * 1_000_000 + time.getNano() / 1_000);
      return bound.put(name).array();
    }

    /** The same run in another state. What {@code state} doesn't change stays. */
    Run in(RunState next, Instant ends, Instant approved, Instant released, Instant ended) {
      return new Run(id, owner, connection, helper, task, next, sealed, version + 1, askedAt, ends, approved, released,
        ended);
    }

    Run sealedAs(byte[] envelope) {
      return new Run(id, owner, connection, helper, task, state, envelope, version, askedAt, endsAt, approvedAt,
        releasedAt, endedAt);
    }

    @Override
    public String toString() {
      return "RunRow[" + id + "]";
    }
  }
}
