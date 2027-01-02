package dev.keynest.manager.helper;

import dev.keynest.manager.keyring.VaultKeys;
import dev.keynest.seal.KeynestSeal;
import dev.keynest.seal.SealFormat;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * Seals and opens the rows behind agent runs (ADR-0047 §5): always Seal v2, with the key {@link VaultKeys} chooses for
 * the owner, under the AAD {@code "keynest:agent-run:v1" || kind (1) || ownerId (16) || rowId (16) || rowVersion (8) ||
 * bound}, numbers big-endian. {@code bound} is what the row's kind adds: its state, digest, helper and times. So someone
 * who can write to the database but lacks the vault keys can't add or edit a row, move it to another owner or make it
 * last longer. They can put back an older copy of one.
 */
@Component
final class HelperSeals {
  /** What a row is, so that one kind never opens as another. The codes are stored; never reuse one. */
  enum Kind {
    HELPER(1), SESSION(2), TASK(3), ASK(4), RUN(5);

    private final byte code;

    Kind(int code) {
      this.code = (byte) code;
    }
  }

  /** The keyring could not give the key that opens a row, so nothing is known about the row. */
  static final class Unavailable extends RuntimeException {
    private static final long serialVersionUID = 1L;

    Unavailable() {
      super("agent run row refused: its key is not available", null, false, false);
    }
  }

  private static final byte[] DOMAIN = "keynest:agent-run:v1".getBytes(StandardCharsets.US_ASCII);
  private final KeynestSeal seal;
  private final VaultKeys keys;

  HelperSeals(KeynestSeal seal, VaultKeys keys) {
    this.seal = Objects.requireNonNull(seal, "seal");
    this.keys = Objects.requireNonNull(keys, "keys");
  }

  /** Runs inside the owner's write transaction, under the owner lock. */
  byte[] seal(Kind kind, UUID owner, UUID row, long version, byte[] bound, byte[] plain) {
    try (VaultKeys.WriteKey write = keys.forWrite(owner)) {
      return write.seal(seal, plain, aad(kind, owner, row, version, bound), true);
    } finally {
      Arrays.fill(plain, (byte) 0);
    }
  }

  /**
   * What a row sealed, or empty when this row is not one that Keynest sealed under the owner's own key.
   *
   * @throws Unavailable when the keyring can't give the key
   */
  Optional<byte[]> open(Kind kind, UUID owner, UUID row, long version, byte[] bound, byte[] sealed) {
    byte[] key = null;
    try {
      // With the keyring on, a row that names no data key of its owner is never opened (as run tokens, ADR-0043 §3).
      if (foreign(owner, sealed))
        return Optional.empty();
      key = keys.forRead(owner, sealed);
      return Optional.of(seal.open(sealed, key, aad(kind, owner, row, version, bound), EnumSet.of(SealFormat.V2)));
    } catch (IllegalArgumentException damaged) {
      // An envelope that fails or is malformed.
      return Optional.empty();
    } catch (RuntimeException unopened) {
      // Never keep the cause: it may name envelope or key details.
      throw new Unavailable();
    } finally {
      if (key != null)
        Arrays.fill(key, (byte) 0);
    }
  }

  // ---- what each kind of row seals -----------------------------------------------------------------------------------

  Optional<String> name(HelperRows.Helper row) {
    return open(Kind.HELPER, row.owner(), row.id(), row.version(), HelperRows.Helper.BOUND, row.sealed())
      .map(HelperNames::text);
  }

  boolean genuine(HelperRows.Session row) {
    return open(Kind.SESSION, row.owner(), row.helper(), row.version(), row.bound(), row.sealed()).isPresent();
  }

  boolean genuine(HelperRows.Ask row) {
    return open(Kind.ASK, row.owner(), row.connection(), row.version(), row.bound(), row.sealed()).isPresent();
  }

  /** Empty too for details that this release wouldn't write. */
  Optional<TaskDetails> details(HelperRows.Task row) {
    try {
      return open(Kind.TASK, row.owner(), row.id(), row.version(), row.bound(), row.sealed())
        .map(TaskDetails::fromBytes);
    } catch (IllegalArgumentException notReadable) {
      return Optional.empty();
    }
  }

  /** Empty too for a plan that this release wouldn't write. */
  Optional<RunPlan> plan(HelperRows.Run row) {
    try {
      return open(Kind.RUN, row.owner(), row.id(), row.version(), row.bound(), row.sealed()).map(RunPlan::fromBytes);
    } catch (IllegalArgumentException notReadable) {
      return Optional.empty();
    }
  }

  /** {@code row} with this plan sealed for its state, times and version. */
  HelperRows.Run seal(HelperRows.Run row, RunPlan plan) {
    return row.sealedAs(seal(Kind.RUN, row.owner(), row.id(), row.version(), row.bound(), plan.toBytes()));
  }

  /** Whether the keyring is on and this envelope names no data key that its owner has, so that nothing opens it. */
  boolean foreign(UUID owner, byte[] sealed) {
    return keys.keyringEnabled() && !keys.namesOwnDataKey(owner, sealed);
  }

  boolean retiring(UUID owner, byte[] sealed) {
    return keys.namesRetiringDataKey(owner, sealed);
  }

  static byte[] aad(Kind kind, UUID owner, UUID row, long version, byte[] bound) {
    if (version < 1)
      throw new IllegalArgumentException("agent run row not valid");
    return ByteBuffer.allocate(DOMAIN.length + 1 + 32 + Long.BYTES + bound.length).put(DOMAIN).put(kind.code)
      .putLong(owner.getMostSignificantBits()).putLong(owner.getLeastSignificantBits())
      .putLong(row.getMostSignificantBits()).putLong(row.getLeastSignificantBits()).putLong(version).put(bound).array();
  }
}
