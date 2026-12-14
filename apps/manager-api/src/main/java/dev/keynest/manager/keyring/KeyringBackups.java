package dev.keynest.manager.keyring;

import dev.keynest.manager.anchor.AnchorLog;
import dev.keynest.manager.anchor.AnchorLogException;
import dev.keynest.manager.state.StateDirectory;
import dev.keynest.manager.state.StateDirectoryException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalInt;
import java.util.Set;
import java.util.UUID;

/**
 * Keyring backups and restores (ADR-0026 §5). Each is an operator action that runs alone in its start.
 *
 * <p>
 * <b>Backup</b> ({@code keynest.keyring.backup=<path>}): writes the keyring, encrypted under the backup passphrase, to a
 * new file with mode {@code 0600}, never over an existing file or through a symbolic link, and never inside the state
 * directory. The start then stops. Left set, the next start refuses because the file exists.
 *
 * <p>
 * <b>Restore</b> ({@code keynest.keyring.restore} with {@code keynest.keyring.restore-from=<path>}): runs before the
 * keyring is opened, so it also works when the keyring file was lost. With {@code request}, the start opens the backup,
 * works out the merged keyring ({@link KeyringMerge}), refuses if any master key stored data still need is missing,
 * logs counts only, writes the restore code to {@code keyring/codes/restore.code} and stops. With the code, the start
 * does the same work again, refuses on any difference, writes the merged keyring atomically and continues.
 *
 * <p>
 * The restore code cannot come from the current active key, which may be lost: its key is derived with HKDF from the
 * <b>backup's</b> active master key, info {@code keynest-keyring/v1/restore}, so only someone who holds the passphrase
 * can compute it. Its MAC input is
 *
 * <pre>
 * SHA-256(backup file) (32) || SHA-256(current keyring file), or 32 zero bytes when there is none (32)
 *   || database digest (32) || current epoch, or 16 zero bytes (16) || current counter, or 0 (8, big-endian)
 *   || keys added (4) || keys present (4) || key bytes restored (4) || keys still missing (4)
 *   || completes rotation (1)
 * </pre>
 *
 * The database digest is SHA-256 over the master key IDs stored data keys are wrapped with, sorted by their UTF-8 bytes,
 * each as {@code length (1) || UTF-8}, then one byte: 1 when items under the legacy key exist, else 0. A changed backup,
 * keyring or database state therefore no longer matches. Codes, passphrases and key bytes never
 * appear in the log or in a message.
 */
final class KeyringBackups {

  private static final Logger LOG = LoggerFactory.getLogger(KeyringBackups.class);
  private static final Set<PosixFilePermission> OWNER_ONLY = PosixFilePermissions.fromString("rw-------");

  /** A start that wrote a keyring backup stops with this; its message names the file, never the passphrase. */
  static final class BackupWritten extends IllegalStateException {
    BackupWritten(String message) {
      super(message);
    }
  }

  private final StateDirectory directory;
  private final KeyringBackupFile format;
  private final KeyringCodeFiles codes;
  private final SecureRandom random;
  private final Clock clock;

  KeyringBackups(StateDirectory directory, KeyringBackupFile format, SecureRandom random, Clock clock) {
    this.directory = Objects.requireNonNull(directory, "directory");
    this.format = Objects.requireNonNull(format, "format");
    this.codes = new KeyringCodeFiles(directory);
    this.random = Objects.requireNonNull(random, "random");
    this.clock = Objects.requireNonNull(clock, "clock");
  }

  /** Writes the backup of {@code keyring} to {@code target} and stops the start with {@link BackupWritten}. */
  void backup(KeyringFile keyring, String target, String passphraseFile) {
    Path path = backupPath(target);
    char[] passphrase = KeyringPassphrase.read(Path.of(passphraseFile.strip()));
    byte[] file = null;
    byte[] written = null;
    KeyringFile check = null;
    boolean verified = false;
    try {
      file = format.encode(keyring, passphrase, random);
      writeNew(path, file);
      // Read the file back and open it with the passphrase, so a backup that cannot be restored is never reported.
      // writeNew created the file, so on any failure from here it is ours to remove.
      try {
        written = readFile(path, KeyringBackupFile.MAX_FILE_BYTES, "keynest.keyring.backup");
        check = format.decode(written, passphrase);
        verified = sameKeyring(check, keyring);
      } catch (RuntimeException e) {
        verified = false;
      }
      if (!verified) {
        deleteQuietly(path);
        throw new IllegalStateException("keynest.keyring.backup refused: " + path + " did not read back unchanged "
          + "and was removed; check the disk and try again");
      }
    } finally {
      Arrays.fill(passphrase, '\0');
      clear(file, written);
      if (check != null)
        check.destroy();
    }
    LOG.warn("Keyring backup written to {}. It holds {} master keys, including the pending key the next rotation "
      + "activates.", path, keyring.keys().size());
    throw new BackupWritten("keyring: the keyring backup was written to " + path + ". Remove keynest.keyring.backup, "
      + "delete the passphrase file, keep the passphrase offline and apart from the backup, then start Keynest again.");
  }

  /**
   * Runs a restore before the keyring is opened. A request stops the start with {@link KeyringOperations.CodeIssued};
   * a matching code writes the merged keyring and returns.
   */
  void restore(String value, String from, String passphraseFile, KeyringBootstrap.Inputs inputs) {
    restore(value, from, passphraseFile, inputs, KeyringFileCodec.plain());
  }

  /**
   * As above, with the keyring file read and written in {@code codec}'s mode: with unlock at startup, the current file
   * opens with the unlock secret and the merged keyring is written locked (ADR-0026 §5).
   */
  void restore(String value, String from, String passphraseFile, KeyringBootstrap.Inputs inputs,
    KeyringFileCodec codec) {
    Objects.requireNonNull(inputs, "inputs");
    Objects.requireNonNull(codec, "codec");
    String setting = value.strip();
    Path backupPath = absolute(from, "keynest.keyring.restore-from");
    byte[] backupBytes = readFile(backupPath, KeyringBackupFile.MAX_FILE_BYTES, "keynest.keyring.restore");
    Path keyringPath = directory.subdirectory(KeyringFile.DIRECTORY).resolve(KeyringFile.FILE_NAME);
    byte[] currentBytes = directory.read(keyringPath, KeyringBackupFile.MAX_FILE_BYTES);
    KeyringFile backup = null;
    KeyringFile current = null;
    KeyringMerge.Result merge = null;
    try {
      char[] passphrase = KeyringPassphrase.read(Path.of(passphraseFile.strip()));
      try {
        backup = format.decode(backupBytes, passphrase);
      } finally {
        Arrays.fill(passphrase, '\0');
      }
      if (currentBytes != null)
        current = decodeCurrent(currentBytes, codec);
      merge = KeyringMerge.merge(current, backup, inputs.inventory().wrappingKeyIds(), random, clock.instant());
      int missing = missingKeys(merge.keyring(), inputs.inventory());
      OptionalInt unverifiableLogs = anchorLogsMissingKeys(merge.keyring());
      LOG.info(
        "Keyring restore from {}: {} master keys added, {} already present, {} removed key bytes restored, "
          + "rotation completed from the backup's pending key: {}, master keys still missing: {}, rollback anchor "
          + "logs whose master key is still missing: {}.",
        backupPath, merge.added(), merge.present(), merge.bytesRestored(), merge.completesRotation() ? "yes" : "no",
        missing, unverifiableLogs.isPresent() ? unverifiableLogs.getAsInt() : "unknown");
      if (unverifiableLogs.isEmpty())
        LOG.warn("The rollback anchor logs could not be read, so the restore cannot count them. With the rollback "
          + "anchor on, the start after the restore checks them and refuses if one cannot be read.");
      else if (unverifiableLogs.getAsInt() > 0)
        // ADR-0026 §5: such a log cannot be verified; with the anchor on, the start after the restore refuses and
        // writes a re-anchor code (ADR-0025 §4).
        LOG.warn(
          "{} rollback anchor logs name a master key the restored keyring does not have. With the rollback "
            + "anchor on, the start after the restore reports them as unverifiable logs and writes a re-anchor code: "
            + "starting with keynest.vault.anchor.reanchor set to it accepts the database as it is now.",
          unverifiableLogs.getAsInt());
      if (missing > 0)
        throw new IllegalStateException("keynest.keyring.restore refused: after the merge, " + missing + " master keys "
          + "that stored data needs are still missing; a newer keyring backup is needed");
      KeyringBootstrap.check(merge.keyring(), inputs);
      byte[] input = macInput(backupBytes, currentBytes, databaseDigest(inputs.inventory()), current, merge, missing);
      String code;
      byte[] key = backup.active().keyCopy();
      try {
        code = KeyringCodes.compute(key, KeyringCodes.Action.RESTORE, input);
      } finally {
        Arrays.fill(key, (byte) 0);
      }
      if (KeyringCodes.REQUEST.equalsIgnoreCase(setting)) {
        byte[] epoch = current == null ? new byte[KeyringFile.EPOCH_BYTES] : current.epoch();
        Path path = codes.issue(KeyringCodes.Action.RESTORE, KeyringCodes.ALL, epoch,
          current == null ? 0 : current.counter(), code);
        LOG.warn("Keyring one-time code for {} issued: read it from {}.", KeyringCodes.Action.RESTORE.id(), path);
        throw new KeyringOperations.CodeIssued("keyring: the one-time code for keynest.keyring.restore was written to "
          + path + ". Start Keynest again with keynest.keyring.restore set to that code, and the same backup file and "
          + "passphrase file.");
      }
      if (!KeyringCodes.matches(code, setting))
        throw new IllegalStateException("keynest.keyring.restore refused: the code does not match. The backup, the "
          + "keyring or the database changed since the code was issued, or the code was already used; remove the "
          + "setting, or start with keynest.keyring.restore=request for a new code");
      KeyringBootstrap.write(directory, keyringPath, merge.keyring(), codec);
      codes.remove(KeyringCodes.Action.RESTORE);
      LOG.warn(
        "Keyring restored from {}: the keyring file now holds {} master keys and a new epoch, so every earlier "
          + "keyring code stops working. Back up the Keynest state directory now.",
        backupPath, merge.keyring().keys().size());
    } finally {
      clear(backupBytes, currentBytes);
      if (backup != null)
        backup.destroy();
      if (current != null)
        current.destroy();
      if (merge != null)
        merge.keyring().destroy();
    }
  }

  private static KeyringFile decodeCurrent(byte[] bytes, KeyringFileCodec codec) {
    try {
      return codec.decode(bytes);
    } catch (KeyringFileException | IllegalStateException e) {
      // Fixed messages only: a codec refusal names the unlock setting, never the secret or key bytes.
      // A wrong unlock secret looks like a damaged file: check the secret before discarding a keyring with newer keys.
      String advice = KeyringBackupFile.UNLOCK_UNREADABLE.equals(e.getMessage())
        ? "check KEYNEST_KEYRING_UNLOCK_FILE first; only if the secret is right, move the file out of the Keynest "
          + "state directory to restore from the backup alone"
        : "move it out of the Keynest state directory to restore from the backup alone";
      throw new IllegalStateException(
        "keynest.keyring.restore refused: the current keyring file cannot be read (" + e.getMessage() + "); " + advice);
    }
  }

  /**
   * Anchor logs that name a master key whose bytes the merged keyring lacks (ADR-0026 §5): counted for the operator, not
   * refused, since re-anchoring rebuilds them. Logs are read whether or not the anchor is on, and a log that cannot be
   * read leaves the count unknown rather than stopping a restore that may not involve the anchor.
   */
  OptionalInt anchorLogsMissingKeys(KeyringFile merged) {
    Map<UUID, String> named;
    try {
      named = new AnchorLog(directory, new KeyringFileAnchorKeys(merged)).namedKeys();
    } catch (AnchorLogException | StateDirectoryException e) {
      return OptionalInt.empty();
    }
    int missing = 0;
    for (String keyId : named.values())
      if (merged.keys().stream().noneMatch(key -> key.id().equals(keyId) && key.hasKeyBytes()))
        missing++;
    return OptionalInt.of(missing);
  }

  /** Master keys that stored data keys or items need and the merged keyring cannot supply. */
  static int missingKeys(KeyringFile merged, VaultEnvelopeInventory inventory) {
    int missing = 0;
    for (String keyId : inventory.wrappingKeyIds())
      // A wrapped key that does not parse names no key at all; the startup checks refuse it on their own.
      if (!VaultEnvelopeInventory.UNREADABLE.equals(keyId) && !VaultKeys.canUnwrapWith(merged, keyId))
        missing++;
    if (inventory.legacyEnvelopes() > 0 && merged.legacy().isEmpty())
      missing++;
    return missing;
  }

  static byte[] macInput(byte[] backupFile, byte[] currentFile, byte[] databaseDigest, KeyringFile current,
    KeyringMerge.Result merge, int missing) {
    return ByteBuffer.allocate(32 + 32 + 32 + KeyringFile.EPOCH_BYTES + Long.BYTES + 4 * Integer.BYTES + 1)
      .put(sha256(backupFile)).put(currentFile == null ? new byte[32] : sha256(currentFile)).put(databaseDigest)
      .put(current == null ? new byte[KeyringFile.EPOCH_BYTES] : current.epoch())
      .putLong(current == null ? 0 : current.counter()).putInt(merge.added()).putInt(merge.present())
      .putInt(merge.bytesRestored()).putInt(missing).put((byte) (merge.completesRotation() ? 1 : 0)).array();
  }

  /** What the restore depends on in the database: the wrapping master key IDs and whether legacy items exist. */
  static byte[] databaseDigest(VaultEnvelopeInventory inventory) {
    List<byte[]> ids = new ArrayList<>();
    for (String keyId : inventory.wrappingKeyIds())
      ids.add(keyId.getBytes(StandardCharsets.UTF_8));
    ids.sort(Arrays::compareUnsigned);
    MessageDigest digest = sha256();
    for (byte[] id : ids) {
      digest.update((byte) id.length);
      digest.update(id);
    }
    digest.update((byte) (inventory.legacyEnvelopes() > 0 ? 1 : 0));
    return digest.digest();
  }

  /**
   * The backup target: an absolute, normalized path whose directory exists, outside the state directory, that does not
   * exist yet.
   */
  private Path backupPath(String target) {
    Path path = absolute(target, "keynest.keyring.backup");
    Path parent = path.getParent();
    if (parent == null || !Files.isDirectory(parent))
      throw new IllegalStateException(
        "keynest.keyring.backup refused: the directory " + parent + " does not exist; create it first");
    Path state = directory.path().toAbsolutePath().normalize();
    if (path.startsWith(state) || realPath(parent).startsWith(realPath(state)))
      throw new IllegalStateException("keynest.keyring.backup refused: the backup must not be inside the Keynest "
        + "state directory; back the two up separately (ADR-0026 §5)");
    if (Files.exists(path, LinkOption.NOFOLLOW_LINKS))
      throw new IllegalStateException("keynest.keyring.backup refused: " + path + " already exists, and a backup never "
        + "replaces a file. Remove keynest.keyring.backup if that backup was already written, or choose a new path");
    return path;
  }

  private static Path absolute(String value, String setting) {
    Path path = Path.of(value.strip());
    if (!path.isAbsolute())
      throw new IllegalStateException(setting + " refused: " + path + " is not an absolute path");
    return path.normalize();
  }

  private static Path realPath(Path path) {
    try {
      return path.toRealPath();
    } catch (IOException e) {
      return path;
    }
  }

  /** Creates {@code path} with mode {@code 0600}, never following a link and never replacing a file, and syncs it. */
  private static void writeNew(Path path, byte[] content) {
    boolean created = false;
    try (FileChannel channel = FileChannel.open(path,
      Set.<OpenOption>of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS),
      PosixFilePermissions.asFileAttribute(OWNER_ONLY))) {
      created = true;
      ByteBuffer buffer = ByteBuffer.wrap(content);
      while (buffer.hasRemaining())
        channel.write(buffer);
      channel.force(true);
    } catch (FileAlreadyExistsException e) {
      throw new IllegalStateException(
        "keynest.keyring.backup refused: " + path + " already exists, and a backup " + "never replaces a file");
    } catch (IOException | UnsupportedOperationException e) {
      // created is false when the file could not be made at all: nothing of ours to remove.
      if (created)
        deleteQuietly(path);
      throw new IllegalStateException("keynest.keyring.backup refused: " + path + " cannot be written");
    }
    Path parent = path.getParent();
    if (parent != null)
      syncDirectory(parent);
  }

  private static void syncDirectory(Path directory) {
    try (FileChannel channel = FileChannel.open(directory, StandardOpenOption.READ)) {
      channel.force(true);
    } catch (IOException e) {
      // Best effort: some file systems cannot sync a directory.
    }
  }

  private static void deleteQuietly(Path path) {
    try {
      Files.deleteIfExists(path);
    } catch (IOException e) {
      // The refusal names the file; the operator removes a partial file.
    }
  }

  private static byte[] readFile(Path path, int maxBytes, String setting) {
    try (InputStream in = Files.newInputStream(path)) {
      byte[] bytes = in.readNBytes(maxBytes + 1);
      if (bytes.length > maxBytes) {
        Arrays.fill(bytes, (byte) 0);
        throw new IllegalStateException(setting + " refused: " + path + " is too large to be a keyring backup");
      }
      return bytes;
    } catch (IOException e) {
      throw new IllegalStateException(setting + " refused: the keyring backup " + path + " cannot be read");
    }
  }

  private static boolean sameKeyring(KeyringFile a, KeyringFile b) {
    byte[] left = a.encode();
    byte[] right = b.encode();
    try {
      return MessageDigest.isEqual(left, right);
    } finally {
      clear(left, right);
    }
  }

  private static byte[] sha256(byte[] bytes) {
    return sha256().digest(bytes);
  }

  private static MessageDigest sha256() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is unavailable", e);
    }
  }

  private static void clear(byte[]... buffers) {
    for (byte[] buffer : buffers)
      if (buffer != null)
        Arrays.fill(buffer, (byte) 0);
  }
}
