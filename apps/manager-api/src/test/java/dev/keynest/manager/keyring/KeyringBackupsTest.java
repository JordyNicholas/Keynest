package dev.keynest.manager.keyring;

import dev.keynest.manager.anchor.AnchorLog;
import dev.keynest.manager.state.StateDirectory;
import dev.keynest.manager.state.StateDirectoryLocation;
import dev.keynest.seal.KeynestSeal;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static dev.keynest.manager.keyring.SweepFixture.NOW;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Keyring backups and restores (ADR-0026 §5) against a real state directory, with a fast key derivation. */
@ExtendWith(OutputCaptureExtension.class)
class KeyringBackupsTest {

  private static final String PASSPHRASE = "Synthetic backup passphrase 42";
  private static final Pattern CODE_LINE = Pattern.compile("(?m)^code=([A-Z2-7]{16})$");
  private static final HexFormat HEX = HexFormat.of();

  @TempDir
  Path temp;
  private Path state;
  private StateDirectory directory;
  private Path keyringFile;
  private Path passphraseFile;
  private final KeyringBackupFile format = new KeyringBackupFile(new KeynestSeal(), KeyringBackupFileTest.FAST);

  @BeforeEach
  void open() throws IOException {
    state = Files.createDirectory(temp.resolve("state"));
    Files.setPosixFilePermissions(state, PosixFilePermissions.fromString("rwx------"));
    directory = StateDirectory.open(new StateDirectoryLocation(state, false));
    keyringFile = directory.subdirectory(KeyringFile.DIRECTORY).resolve(KeyringFile.FILE_NAME);
    passphraseFile = temp.resolve("passphrase");
    Files.writeString(passphraseFile, PASSPHRASE + "\n");
  }

  @AfterEach
  void close() {
    directory.close();
  }

  @Test
  void aBackupIsANewOwnerOnlyFileThatOpensWithThePassphraseAndTheStartStops(CapturedOutput output) throws IOException {
    KeyringFile keyring = SweepFixture.keyring(3, NOW);
    Path target = temp.resolve("backups/keyring.knbackup");
    Files.createDirectories(target.getParent());

    assertThatThrownBy(() -> backups().backup(keyring, target.toString(), passphraseFile.toString()))
      .isInstanceOf(KeyringBackups.BackupWritten.class).hasMessageContaining(target.toString())
      .hasMessageContaining("Remove keynest.keyring.backup");

    assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(target))).isEqualTo("rw-------");
    KeyringFile opened = format.decode(Files.readAllBytes(target), PASSPHRASE.toCharArray());
    assertThat(opened.encode()).isEqualTo(keyring.encode());
    assertThat(output).contains("Keyring backup written to " + target).doesNotContain(PASSPHRASE);

    // Left set, the next start refuses instead of replacing the file.
    byte[] first = Files.readAllBytes(target);
    assertThatThrownBy(() -> backups().backup(keyring, target.toString(), passphraseFile.toString()))
      .hasMessageContaining("already exists, and a backup never replaces a file");
    assertThat(Files.readAllBytes(target)).isEqualTo(first);
  }

  @Test
  void aBackupNeverFollowsALinkNorGoesInsideTheStateDirectoryNorIntoAMissingDirectory() throws IOException {
    KeyringFile keyring = SweepFixture.keyring(0, null);
    Path elsewhere = temp.resolve("elsewhere");
    Path link = Files.createSymbolicLink(temp.resolve("link.knbackup"), elsewhere);
    assertThatThrownBy(() -> backups().backup(keyring, link.toString(), passphraseFile.toString()))
      .hasMessageContaining("already exists");
    assertThat(elsewhere).doesNotExist();

    assertThatThrownBy(
      () -> backups().backup(keyring, state.resolve("keyring.knbackup").toString(), passphraseFile.toString()))
      .hasMessageStartingWith(
        "keynest.keyring.backup refused: the backup must not be inside the Keynest state directory");
    Path stateLink = Files.createSymbolicLink(temp.resolve("state-link"), state);
    assertThatThrownBy(
      () -> backups().backup(keyring, stateLink.resolve("keyring.knbackup").toString(), passphraseFile.toString()))
      .hasMessageContaining("must not be inside the Keynest state directory");

    assertThatThrownBy(
      () -> backups().backup(keyring, temp.resolve("missing/keyring.knbackup").toString(), passphraseFile.toString()))
      .hasMessageContaining("does not exist; create it first");
  }

  @Test
  void aBackupNeedsAPassphraseThatMeetsTheRules() throws IOException {
    Files.writeString(passphraseFile, "too short\n");
    Path target = temp.resolve("keyring.knbackup");
    assertThatThrownBy(
      () -> backups().backup(SweepFixture.keyring(0, null), target.toString(), passphraseFile.toString()))
      .hasMessageStartingWith("keyring backup passphrase refused");
    assertThat(target).doesNotExist();
  }

  @Test
  void aRestoreOntoALostKeyringIssuesACodeThenWritesTheBackupsKeysWithANewEpoch(CapturedOutput output)
    throws IOException {
    KeyringFile backup = SweepFixture.keyring(4, NOW);
    Path backupPath = writeBackup(backup);
    var inputs = inputs(Set.of(backup.active().id()), 0);

    assertThatThrownBy(() -> backups().restore("request", backupPath.toString(), passphraseFile.toString(), inputs))
      .isInstanceOf(KeyringOperations.CodeIssued.class).hasMessageContaining(codeFile().toString());
    assertThat(keyringFile).doesNotExist();
    String code = code();
    assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(codeFile()))).isEqualTo("rw-------");
    assertThat(output).contains("2 master keys added")
      .contains("rotation completed from the backup's pending key: no, master keys still missing: 0");

    assertThatThrownBy(
      () -> backups().restore("ABCDEFGHIJKLMNOP", backupPath.toString(), passphraseFile.toString(), inputs))
      .hasMessageStartingWith("keynest.keyring.restore refused: the code does not match");
    backups().restore(code.toLowerCase(), backupPath.toString(), passphraseFile.toString(), inputs);

    KeyringFile restored = KeyringFile.decode(Files.readAllBytes(keyringFile));
    assertThat(restored.active().id()).isEqualTo(backup.active().id());
    assertThat(restored.counter()).isEqualTo(5);
    assertThat(restored.epoch()).isNotEqualTo(backup.epoch());
    assertThat(codeFile()).doesNotExist();
    assertThat(output).contains("Keyring restored from " + backupPath).doesNotContain(code)
      .doesNotContain(code.toLowerCase()).doesNotContain(PASSPHRASE);

    // Left set, the code no longer matches: the keyring file and its epoch changed.
    assertThatThrownBy(() -> backups().restore(code, backupPath.toString(), passphraseFile.toString(), inputs))
      .hasMessageStartingWith("keynest.keyring.restore refused: the code does not match");
  }

  @Test
  void aRestoreCountsTheAnchorLogsWhoseKeyIsStillMissingAndGoesOnWhenTheyCannotBeRead(CapturedOutput output)
    throws IOException {
    KeyringFile backup = SweepFixture.keyring(4, NOW);
    Path backupPath = writeBackup(backup);
    var inputs = inputs(Set.of(backup.active().id()), 0);
    // One log under the backup's key, one under a key neither keyring has.
    new AnchorLog(directory, new KeyringFileAnchorKeys(backup))
      .create(UUID.fromString("3f2504e0-4f89-41d3-9a0c-0305e82c3301"));
    Path lost = directory.subdirectory(directory.subdirectory("anchor"), "users")
      .resolve("3f2504e0-4f89-41d3-9a0c-0305e82c3302.log");
    new AnchorLog(directory, new KeyringFileAnchorKeys(SweepFixture.keyring(4, NOW)))
      .create(UUID.fromString("3f2504e0-4f89-41d3-9a0c-0305e82c3302"));

    assertThatThrownBy(() -> backups().restore("request", backupPath.toString(), passphraseFile.toString(), inputs))
      .isInstanceOf(KeyringOperations.CodeIssued.class);
    assertThat(output).contains("rollback anchor logs whose master key is still missing: 1.")
      .contains("1 rollback anchor logs name a master key the restored keyring does not have");

    // An unreadable log leaves the count unknown; the restore itself goes on.
    Files.write(lost, new byte[]{1, 2, 3});
    backups().restore(code(), backupPath.toString(), passphraseFile.toString(), inputs);
    assertThat(output).contains("rollback anchor logs whose master key is still missing: unknown.")
      .contains("The rollback anchor logs could not be read");
    assertThat(KeyringFile.decode(Files.readAllBytes(keyringFile)).active().id()).isEqualTo(backup.active().id());
  }

  @Test
  void aChangedBackupKeyringOrDatabaseBetweenTheTwoStartsRefusesTheCode() throws IOException {
    KeyringFile current = SweepFixture.keyring(2, NOW);
    KeyringBootstrap.write(directory, keyringFile, current);
    KeyringFile backup = SweepFixture.keyring(1, null);
    Path backupPath = writeBackup(backup);
    var inputs = inputs(Set.of(current.active().id()), 0);

    String code = request(backupPath, inputs);

    // Another backup of the same keyring: a new salt and nonce, so another file.
    Path other = writeBackup(backup);
    assertThatThrownBy(() -> backups().restore(code, other.toString(), passphraseFile.toString(), inputs))
      .hasMessageStartingWith("keynest.keyring.restore refused: the code does not match");
    // The database changed: stored data keys now also name a backup key.
    var changed = inputs(Set.of(current.active().id(), backup.active().id()), 0);
    assertThatThrownBy(() -> backups().restore(code, backupPath.toString(), passphraseFile.toString(), changed))
      .hasMessageStartingWith("keynest.keyring.restore refused: the code does not match");
    // The keyring changed: a backup confirmation counted an operation.
    KeyringBootstrap.write(directory, keyringFile, current.backupConfirmed(NOW.plusSeconds(1)));
    assertThatThrownBy(() -> backups().restore(code, backupPath.toString(), passphraseFile.toString(), inputs))
      .hasMessageStartingWith("keynest.keyring.restore refused: the code does not match");
  }

  @Test
  void aMergeOntoTheCurrentKeyringKeepsItsActiveKeyAndRestoresRemovedBytes() throws IOException {
    MasterKey retired = SweepFixture.master(MasterKeyState.RETIRED, NOW.minusSeconds(100));
    KeyringFile backup = SweepFixture.keyring(1, null, retired);
    List<MasterKey> currentKeys = new ArrayList<>(List.of(SweepFixture.master(MasterKeyState.ACTIVE, NOW),
      SweepFixture.master(MasterKeyState.PENDING, NOW), retired.withoutKeyBytes()));
    KeyringFile current = new KeyringFile(new byte[16], 6, NOW, currentKeys);
    KeyringBootstrap.write(directory, keyringFile, current);
    Path backupPath = writeBackup(backup);
    var inputs = inputs(Set.of(current.active().id(), retired.id()), 0);

    String code = request(backupPath, inputs);
    backups().restore(code, backupPath.toString(), passphraseFile.toString(), inputs);

    KeyringFile merged = KeyringFile.decode(Files.readAllBytes(keyringFile));
    assertThat(merged.active().id()).isEqualTo(current.active().id());
    assertThat(merged.counter()).isEqualTo(7);
    assertThat(merged.lastBackup()).contains(NOW);
    assertThat(VaultKeys.canUnwrapWith(merged, retired.id())).isTrue();
    assertThat(merged.keys()).hasSize(5);
  }

  @Test
  void aRestoreThatLeavesAKeyMissingIsRefusedBeforeAnyCode() throws IOException {
    KeyringFile backup = SweepFixture.keyring(0, null);
    Path backupPath = writeBackup(backup);
    var newerKey = inputs(Set.of("mk:" + "ab".repeat(16)), 0);
    assertThatThrownBy(() -> backups().restore("request", backupPath.toString(), passphraseFile.toString(), newerKey))
      .hasMessage("keynest.keyring.restore refused: after the merge, 1 master keys that stored data needs are still "
        + "missing; a newer keyring backup is needed");
    var legacyRows = inputs(Set.of(), 3);
    assertThatThrownBy(() -> backups().restore("request", backupPath.toString(), passphraseFile.toString(), legacyRows))
      .hasMessageContaining("1 master keys that stored data needs are still missing");
    assertThat(codeFile()).doesNotExist();
  }

  @Test
  void aWrongPassphraseADamagedCurrentKeyringOrAMissingBackupIsRefused() throws IOException {
    Path backupPath = writeBackup(SweepFixture.keyring(0, null));
    var inputs = inputs(Set.of(), 0);
    Path wrong = temp.resolve("wrong");
    Files.writeString(wrong, "Another synthetic passphrase");
    assertThatThrownBy(() -> backups().restore("request", backupPath.toString(), wrong.toString(), inputs))
      .hasMessage(KeyringBackupFile.UNREADABLE);

    directory.writeAtomically(keyringFile, "damaged".getBytes(StandardCharsets.US_ASCII));
    assertThatThrownBy(() -> backups().restore("request", backupPath.toString(), passphraseFile.toString(), inputs))
      .hasMessageStartingWith("keynest.keyring.restore refused: the current keyring file cannot be read (")
      .hasMessageEndingWith("move it out of the Keynest state directory to restore from the backup alone");
    Files.delete(keyringFile);

    assertThatThrownBy(
      () -> backups().restore("request", temp.resolve("none").toString(), passphraseFile.toString(), inputs))
      .hasMessageEndingWith("cannot be read");
  }

  @Test
  void aDemoKeyIsStillRefusedUnderProduction() throws IOException {
    byte[] demo = HEX.parseHex(dev.keynest.manager.config.VaultKeyProperties.DEMO_KEY_HEX);
    MasterKey legacy = new MasterKey("vault-demo", MasterKeyState.LEGACY, true, NOW, demo);
    KeyringFile backup = SweepFixture.keyring(0, null, legacy);
    Path backupPath = writeBackup(backup);
    var production = new KeyringBootstrap.Inputs("", "vault-demo", true, true,
      new VaultEnvelopeInventory(0, 0, 0, 0, Set.of()));
    assertThatThrownBy(() -> backups().restore("request", backupPath.toString(), passphraseFile.toString(), production))
      .hasMessageContaining("documented demo vault key");
  }

  @Test
  void aBackupThatDoesNotReadBackIsRemovedAndNotReported() throws IOException {
    // A key derivation that gives another key on every call: the file is written, but never opens again.
    java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
    KeyringBackupFile.KeyDerivation drifting = (passphrase, salt, memoryKiB, passes, lanes) -> {
      byte[] key = KeyringBackupFileTest.FAST.derive(passphrase, salt, memoryKiB, passes, lanes);
      key[0] ^= (byte) calls.incrementAndGet();
      return key;
    };
    var unreadable = new KeyringBackups(directory, new KeyringBackupFile(new KeynestSeal(), drifting),
      new SecureRandom(), Clock.fixed(NOW, ZoneOffset.UTC));
    Path target = temp.resolve("keyring.knbackup");
    assertThatThrownBy(
      () -> unreadable.backup(SweepFixture.keyring(0, null), target.toString(), passphraseFile.toString()))
      .isNotInstanceOf(KeyringBackups.BackupWritten.class).hasMessage("keynest.keyring.backup refused: " + target
        + " did not read back unchanged and was removed; check " + "the disk and try again");
    assertThat(target).doesNotExist();
  }

  @Test
  void aRelativePathIsRefusedForTheBackupAndTheRestore() throws IOException {
    assertThatThrownBy(
      () -> backups().backup(SweepFixture.keyring(0, null), "keyring.knbackup", passphraseFile.toString()))
      .hasMessage("keynest.keyring.backup refused: keyring.knbackup is not an absolute path");
    assertThatThrownBy(
      () -> backups().restore("request", "backups/keyring.knbackup", passphraseFile.toString(), inputs(Set.of(), 0)))
      .hasMessage("keynest.keyring.restore-from refused: backups/keyring.knbackup is not an absolute path");
  }

  @Test
  void aKeyringFileOlderThanTheDatabaseIsRefusedWithTheWayOut() throws IOException {
    // A state directory copy put back after a rotation: stored data keys already use its pending key.
    KeyringFile stale = SweepFixture.keyring(2, null);
    KeyringBootstrap.write(directory, keyringFile, stale);
    byte[] before = Files.readAllBytes(keyringFile);
    Path backupPath = writeBackup(stale);
    var rotated = inputs(Set.of(stale.pending().id()), 0);
    assertThatThrownBy(() -> backups().restore("request", backupPath.toString(), passphraseFile.toString(), rotated))
      .hasMessageContaining("so the keyring file is older than the database")
      .hasMessageContaining("Move it out of the Keynest state directory and restore from the keyring backup alone");
    assertThat(Files.readAllBytes(keyringFile)).isEqualTo(before);

    // Moved aside, the same backup completes the rotation.
    Files.delete(keyringFile);
    String code = request(backupPath, rotated);
    backups().restore(code, backupPath.toString(), passphraseFile.toString(), rotated);
    KeyringFile restored = KeyringFile.decode(Files.readAllBytes(keyringFile));
    assertThat(restored.active().id()).isEqualTo(stale.pending().id());
  }

  @Test
  void aBackupWhoseLegacyKeyIsNotTheEnvironmentKeyIsRefused() throws IOException {
    byte[] bytes = new byte[32];
    java.util.Arrays.fill(bytes, (byte) 0x5a);
    MasterKey legacy = new MasterKey("vault-test", MasterKeyState.LEGACY, false, NOW, bytes);
    Path backupPath = writeBackup(SweepFixture.keyring(0, null, legacy));
    var otherKey = new KeyringBootstrap.Inputs("6b".repeat(32), "vault-test", false, false,
      new VaultEnvelopeInventory(1, 0, 1, 0, Set.of()));
    assertThatThrownBy(() -> backups().restore("request", backupPath.toString(), passphraseFile.toString(), otherKey))
      .hasMessageContaining("KEYNEST_VAULT_KEY_HEX or KEYNEST_VAULT_KEY_ID does not match the legacy key");
    assertThat(keyringFile).doesNotExist();
  }

  @Test
  void restoreCodesMatchTheIndependentGenerator() throws IOException {
    byte[] masterA = new byte[32];
    for (int i = 0; i < 32; i++)
      masterA[i] = (byte) (0x20 + i);
    byte[] epochA = new byte[16];
    for (int i = 0; i < 16; i++)
      epochA[i] = (byte) i;
    List<String[]> vectors = vectors();
    assertThat(vectors).hasSize(7);
    for (String[] vector : vectors)
      assertThat(KeyringCodes.compute(HEX.parseHex(vector[1]), KeyringCodes.Action.RESTORE, HEX.parseHex(vector[2])))
        .as(vector[0]).isEqualTo(vector[3]);

    // The Java MAC input is the generator's, byte for byte.
    byte[] backupFile = "synthetic keyring backup file A".getBytes(StandardCharsets.US_ASCII);
    byte[] keyringBytes = "synthetic current keyring file".getBytes(StandardCharsets.US_ASCII);
    String keyX = "mk:" + "0123456789abcdef".repeat(2);
    String keyY = "mk:" + "fedcba9876543210".repeat(2);
    KeyringFile lost = SweepFixture.keyring(0, null);
    assertThat(HEX.formatHex(KeyringBackups.macInput(backupFile, null, digest(Set.of(), false), null,
      new KeyringMerge.Result(lost, 3, 0, 0, false), 0))).isEqualTo(vectorNamed(vectors, "lost-keyring")[2]);
    assertThat(HEX.formatHex(KeyringBackups.macInput(backupFile, null, digest(Set.of(keyX, keyY), false), null,
      new KeyringMerge.Result(lost, 3, 0, 0, true), 0)))
      .isEqualTo(vectorNamed(vectors, "lost-keyring-completes-rotation")[2]);
    KeyringFile current = new KeyringFile(epochA, 7, null,
      List.of(SweepFixture.master(MasterKeyState.ACTIVE, NOW), SweepFixture.master(MasterKeyState.PENDING, NOW)));
    assertThat(HEX.formatHex(KeyringBackups.macInput(backupFile, keyringBytes, digest(Set.of(keyX), true), current,
      new KeyringMerge.Result(current, 1, 2, 1, false), 0))).isEqualTo(vectorNamed(vectors, "merge")[2]);
    assertThat(HEX.formatHex(KeyringBackups.macInput(backupFile, keyringBytes, digest(Set.of(keyX, keyY), true),
      current, new KeyringMerge.Result(current, 1, 2, 1, false), 0)))
      .isEqualTo(vectorNamed(vectors, "merge-other-database")[2]);
    assertThat(vectorNamed(vectors, "merge")[1]).isEqualTo(HEX.formatHex(masterA));
  }

  private static byte[] digest(Set<String> wrappingKeyIds, boolean legacy) {
    return KeyringBackups.databaseDigest(new VaultEnvelopeInventory(0, 0, legacy ? 1 : 0, 0, wrappingKeyIds));
  }

  private KeyringBackups backups() {
    return new KeyringBackups(directory, format, new SecureRandom(), Clock.fixed(NOW, ZoneOffset.UTC));
  }

  private Path writeBackup(KeyringFile keyring) throws IOException {
    Path target = Files.createTempFile(temp, "keyring", ".knbackup");
    Files.write(target, format.encode(keyring, PASSPHRASE.toCharArray(), new SecureRandom()));
    return target;
  }

  private String request(Path backupPath, KeyringBootstrap.Inputs inputs) throws IOException {
    assertThatThrownBy(() -> backups().restore("request", backupPath.toString(), passphraseFile.toString(), inputs))
      .isInstanceOf(KeyringOperations.CodeIssued.class);
    return code();
  }

  private static KeyringBootstrap.Inputs inputs(Set<String> wrappingKeyIds, long legacyRows) {
    return new KeyringBootstrap.Inputs("", "vault-test", false, false, new VaultEnvelopeInventory(
      legacyRows + wrappingKeyIds.size(), wrappingKeyIds.size(), legacyRows, wrappingKeyIds.size(), wrappingKeyIds));
  }

  private Path codeFile() throws IOException {
    return state.toRealPath().resolve("keyring/codes/restore.code");
  }

  private String code() throws IOException {
    Matcher matcher = CODE_LINE.matcher(Files.readString(codeFile()));
    assertThat(matcher.find()).isTrue();
    return matcher.group(1);
  }

  private static List<String[]> vectors() throws IOException {
    List<String[]> vectors = new ArrayList<>();
    try (InputStream in = KeyringBackupsTest.class.getResourceAsStream("keyring-restore-code-known-answers.txt")) {
      if (in == null)
        throw new IllegalStateException("missing keyring-restore-code-known-answers.txt");
      for (String line : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n")) {
        if (line.isBlank() || line.startsWith("#"))
          continue;
        String[] fields = line.split("\\|", -1);
        if (fields.length != 4)
          throw new IllegalStateException("malformed vector line");
        vectors.add(fields);
      }
    }
    return vectors;
  }

  private static String[] vectorNamed(List<String[]> vectors, String name) {
    return vectors.stream().filter(v -> v[0].equals(name)).findFirst().orElseThrow();
  }
}
