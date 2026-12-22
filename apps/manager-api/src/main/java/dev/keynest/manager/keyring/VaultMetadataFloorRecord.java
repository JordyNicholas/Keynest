package dev.keynest.manager.keyring;

import dev.keynest.manager.state.StateDirectory;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

/**
 * The metadata floor Manager raised by itself (ADR-0035 §6): once every stored item's metadata is sealed, a row with
 * plain metadata is refused. Kept in its own file in the state directory, not in {@code vault-floors}, because releases
 * before ADR-0035 refuse unknown lines there and would not start. The file holds exactly one header line and one floor
 * line; anything else is refused. The plain-again mode (§7) removes it; otherwise removing it is the operator's choice.
 */
final class VaultMetadataFloorRecord {

  static final String FILE = "vault-metadata-floor";
  static final String TEXT = "keynest-vault-metadata-floor 1\nmetadata-floor=sealed\n";
  private static final int MAX_BYTES = 128;

  private VaultMetadataFloorRecord() {
  }

  static Path file(StateDirectory directory) {
    return directory.path().resolve(FILE);
  }

  /** Whether the floor is recorded. */
  static boolean read(StateDirectory directory) {
    byte[] content = directory.read(file(directory), MAX_BYTES);
    if (content == null)
      return false;
    if (!TEXT.equals(new String(content, StandardCharsets.UTF_8)))
      throw new IllegalStateException("state file refused: " + FILE + " is not a floor record this Manager wrote; "
        + "restore it from the state directory backup; see docs/operators/metadata-sealing.md");
    return true;
  }

  static void write(StateDirectory directory) {
    directory.writeAtomically(file(directory), TEXT.getBytes(StandardCharsets.UTF_8));
  }

  static void remove(StateDirectory directory) {
    directory.delete(file(directory));
  }
}
