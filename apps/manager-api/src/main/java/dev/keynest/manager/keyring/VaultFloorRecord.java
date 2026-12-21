package dev.keynest.manager.keyring;

import dev.keynest.manager.state.StateDirectory;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * The floors Manager raised by itself (ADR-0033 §5, T05), kept in the state directory so they are never lowered: the
 * Seal floor, the item AAD floor and the legacy key floor. The file holds a header line and one line per raised floor,
 * in a fixed order; anything else is refused, so an edited file stops startup instead of being read loosely. Removing
 * the file is the only way back down, and that is the operator's explicit choice.
 */
record VaultFloorRecord(boolean seal, boolean aad, boolean legacy) {

  static final String FILE = "vault-floors";
  static final VaultFloorRecord NONE = new VaultFloorRecord(false, false, false);
  private static final String HEADER = "keynest-vault-floors 1";
  private static final String SEAL = "seal-floor=v2";
  private static final String AAD = "aad-floor=v2";
  private static final String LEGACY = "legacy-floor=refuse";
  private static final int MAX_BYTES = 256;

  VaultFloorRecord {
    if (aad && !seal || legacy && !seal)
      throw new IllegalArgumentException("the item AAD and legacy floors follow the Seal floor");
  }

  static Path file(StateDirectory directory) {
    return directory.path().resolve(FILE);
  }

  /** The recorded floors, or {@link #NONE} when the file does not exist. */
  static VaultFloorRecord read(StateDirectory directory) {
    byte[] content = directory.read(file(directory), MAX_BYTES);
    if (content == null)
      return NONE;
    return parse(new String(content, StandardCharsets.UTF_8));
  }

  static VaultFloorRecord parse(String text) {
    List<String> lines = text.lines().toList();
    if (!text.endsWith("\n") || lines.isEmpty() || !HEADER.equals(lines.get(0)))
      throw refused();
    Set<String> floors = new LinkedHashSet<>(lines.subList(1, lines.size()));
    if (floors.size() != lines.size() - 1 || !List.of(SEAL, AAD, LEGACY).containsAll(floors))
      throw refused();
    VaultFloorRecord record;
    try {
      record = new VaultFloorRecord(floors.contains(SEAL), floors.contains(AAD), floors.contains(LEGACY));
    } catch (IllegalArgumentException e) {
      throw refused();
    }
    if (!record.text().equals(text))
      throw refused();
    return record;
  }

  private static IllegalStateException refused() {
    return new IllegalStateException("state file refused: " + FILE + " is not a floor record this Manager wrote; "
      + "restore it from the state directory backup; see Floors in docs/operators/seal-format.md");
  }

  /** The union with {@code other}: a floor once raised stays raised. */
  VaultFloorRecord with(VaultFloorRecord other) {
    return new VaultFloorRecord(seal || other.seal, aad || other.aad, legacy || other.legacy);
  }

  String text() {
    StringBuilder text = new StringBuilder(HEADER).append('\n');
    if (seal)
      text.append(SEAL).append('\n');
    if (aad)
      text.append(AAD).append('\n');
    if (legacy)
      text.append(LEGACY).append('\n');
    return text.toString();
  }

  void write(StateDirectory directory) {
    directory.writeAtomically(file(directory), text().getBytes(StandardCharsets.UTF_8));
  }
}
