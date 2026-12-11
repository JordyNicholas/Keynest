package dev.keynest.manager.keyring;

import dev.keynest.manager.state.StateDirectory;

import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;

/**
 * Where one-time codes are shown (ADR-0026 §3, D18): never in the log, but in {@code keyring/codes/<action>.code} in
 * the state directory, written atomically with mode {@code 0600} in a {@code 0700} directory. A file records its code
 * with the action, scope, epoch and operation counter it was made for, so a later start can tell that it is stale
 * without recomputing the code. A file is deleted when its code is used, and at any start whose epoch or counter no
 * longer matches the one it records.
 */
final class KeyringCodeFiles {

  static final String DIRECTORY = "codes";
  static final String SUFFIX = ".code";
  private static final int MAX_FILE_BYTES = 1024;

  private final StateDirectory directory;

  KeyringCodeFiles(StateDirectory directory) {
    this.directory = Objects.requireNonNull(directory, "directory");
  }

  /** Writes the code file for {@code action} and returns its path. A second request replaces the first file. */
  Path issue(KeyringCodes.Action action, String scope, byte[] epoch, long counter, String code) {
    Path file = file(action);
    String content = "# Keynest keyring one-time code. Start Keynest once with keynest.keyring." + action.id()
      + " set to the code below.\n" + "code=" + code + "\n" + "action=" + action.id() + "\n" + "scope=" + scope + "\n"
      + "epoch=" + HexFormat.of().formatHex(epoch) + "\n" + "counter=" + counter + "\n";
    byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
    try {
      directory.writeAtomically(file, bytes);
    } finally {
      Arrays.fill(bytes, (byte) 0);
    }
    return file;
  }

  /** Deletes the code file for {@code action}, if there is one. */
  void remove(KeyringCodes.Action action) {
    directory.delete(file(action));
  }

  /**
   * Deletes every code file that was not made for {@code epoch} and {@code counter}, or that cannot be read as a code
   * file. Returns how many were deleted.
   */
  int removeStale(byte[] epoch, long counter) {
    Path codes = codesDirectory();
    String expectedEpoch = HexFormat.of().formatHex(epoch);
    int removed = 0;
    for (String name : directory.fileNames(codes)) {
      if (!name.endsWith(SUFFIX))
        continue;
      Path file = codes.resolve(name);
      Map<String, String> fields = read(file);
      if (fields == null || !expectedEpoch.equals(fields.get("epoch"))
        || !String.valueOf(counter).equals(fields.get("counter"))) {
        directory.delete(file);
        removed++;
      }
    }
    return removed;
  }

  /** The path of the code file for {@code action}. */
  Path file(KeyringCodes.Action action) {
    return codesDirectory().resolve(action.id() + SUFFIX);
  }

  private Path codesDirectory() {
    return directory.subdirectory(directory.subdirectory(KeyringFile.DIRECTORY), DIRECTORY);
  }

  /** The {@code key=value} fields of a code file, or {@code null} when it is not one. */
  private Map<String, String> read(Path file) {
    byte[] bytes;
    try {
      bytes = directory.read(file, MAX_FILE_BYTES);
    } catch (RuntimeException e) {
      return null;
    }
    if (bytes == null)
      return null;
    String text;
    try {
      text = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
    } catch (CharacterCodingException e) {
      return null;
    } finally {
      Arrays.fill(bytes, (byte) 0);
    }
    Map<String, String> fields = new HashMap<>();
    for (String line : text.split("\n")) {
      if (line.isEmpty() || line.startsWith("#"))
        continue;
      int equals = line.indexOf('=');
      if (equals < 1 || fields.put(line.substring(0, equals), line.substring(equals + 1)) != null)
        return null;
    }
    return fields;
  }
}
