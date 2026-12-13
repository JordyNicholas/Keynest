package dev.keynest.manager.keyring;

import dev.keynest.manager.state.StateDirectory;
import dev.keynest.manager.state.StateDirectoryLocation;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.ZoneOffset;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static dev.keynest.manager.keyring.SweepFixture.NOW;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The startup keyring operations (ADR-0026 §3) against a real state directory and an in-memory data key table. */
@ExtendWith(OutputCaptureExtension.class)
class KeyringOperationsTest {

  private static final Duration YEAR = Duration.ofDays(365);
  private static final String USER = "3f2504e0-4f89-41d3-9a0c-0305e82c3301";
  private static final Pattern CODE_LINE = Pattern.compile("(?m)^code=([A-Z2-7]{16})$");

  @TempDir
  Path temp;
  private StateDirectory directory;
  private Path file;
  private final SweepFixture db = new SweepFixture();

  @BeforeEach
  void open() throws IOException {
    Path state = Files.createDirectory(temp.resolve("state"));
    Files.setPosixFilePermissions(state, PosixFilePermissions.fromString("rwx------"));
    directory = StateDirectory.open(new StateDirectoryLocation(state, false));
    file = directory.subdirectory(KeyringFile.DIRECTORY).resolve(KeyringFile.FILE_NAME);
  }

  @AfterEach
  void close() {
    directory.close();
  }

  @Test
  void aRotationRequestWithoutABackupWritesBothCodesAndStopsWithoutLoggingThem(CapturedOutput output)
    throws IOException {
    KeyringFile keyring = stored(SweepFixture.keyring(0, null));
    byte[] before = Files.readAllBytes(file);

    assertThatThrownBy(() -> operations().run(keyring, settings("request", "", "")))
      .isInstanceOf(KeyringOperations.CodeIssued.class).hasMessageContaining(codeFile("rotate").toString())
      .hasMessageContaining(codeFile("rotate-unbacked").toString()).hasMessageContaining("No confirmed backup");

    String rotate = code("rotate");
    String unbacked = code("rotate-unbacked");
    assertThat(rotate).isNotEqualTo(unbacked);
    assertThat(mode(codeFile("rotate"))).isEqualTo("rw-------");
    assertThat(mode(codeFile("rotate").getParent())).isEqualTo("rwx------");
    assertThat(Files.readAllBytes(file)).as("a request changes nothing").isEqualTo(before);
    assertThat(output.getAll()).contains("Keyring one-time code for rotate issued").doesNotContain(rotate)
      .doesNotContain(unbacked);
  }

  @Test
  void aRotationActivatesThePendingKeyRewrapsEveryDataKeyAndRetiresTheOldKey(CapturedOutput output) {
    KeyringFile keyring = stored(SweepFixture.keyring(0, null));
    String oldActive = keyring.active().id();
    String pending = keyring.pending().id();
    String first = db.store(keyring.active());
    String second = db.store(keyring.active());
    requestRotation(keyring);
    String rotate = code("rotate");
    String unbacked = code("rotate-unbacked");

    KeyringFile rotated = operations().run(reopen(), settings(rotate.toLowerCase(), " " + unbacked + " ", ""));

    assertThat(rotated.active().id()).isEqualTo(pending);
    assertThat(rotated.counter()).isEqualTo(1);
    assertThat(rotated.keys()).filteredOn(key -> key.id().equals(oldActive)).singleElement().satisfies(key -> {
      assertThat(key.state()).isEqualTo(MasterKeyState.RETIRED);
      assertThat(key.hasKeyBytes()).as("retention keeps the bytes").isTrue();
    });
    assertThat(rotated.pending().id()).isNotIn(oldActive, pending);
    for (String id : new String[]{first, second}) {
      assertThat(db.wrappingKeyId(id)).isEqualTo(pending);
      assertThat(db.unwrapWith(id, rotated.active())).isEqualTo(SweepFixture.dataKey(id));
    }
    assertThat(KeyringFile.decode(directory.read(file, KeyringFile.MAX_FILE_BYTES)).encode())
      .isEqualTo(rotated.encode());
    assertThat(codeFile("rotate")).doesNotExist();
    assertThat(codeFile("rotate-unbacked")).doesNotExist();
    assertThat(output.getAll()).contains("Master key rotated").doesNotContain(rotate).doesNotContain(unbacked);

    // The codes are spent: left set, they refuse the next start.
    assertThatThrownBy(() -> operations().run(reopen(), settings(rotate, unbacked, "")))
      .hasMessageStartingWith("keynest.keyring.rotate refused: the code does not match");
  }

  @Test
  void anUnbackedRotationNeedsTheAcknowledgementCode() {
    KeyringFile keyring = stored(SweepFixture.keyring(0, null));
    requestRotation(keyring);
    String rotate = code("rotate");
    String unbacked = code("rotate-unbacked");

    assertThatThrownBy(() -> operations().run(reopen(), settings(rotate, "", "")))
      .hasMessageStartingWith("keynest.keyring.rotate refused: no confirmed backup")
      .hasMessageContaining(codeFile("rotate-unbacked").toString()).hasMessageNotContaining(unbacked);
    assertThatThrownBy(() -> operations().run(reopen(), settings(rotate, rotate, "")))
      .hasMessageStartingWith("keynest.keyring.rotate-unbacked refused: the code does not match");
    assertThatThrownBy(() -> operations().run(reopen(), settings(unbacked, unbacked, "")))
      .as("a code for one action never works for another")
      .hasMessageStartingWith("keynest.keyring.rotate refused: the code does not match");
    assertThat(reopen().counter()).isZero();
  }

  @Test
  void aWrongCodeIsRefusedAndChangesNothing() throws IOException {
    KeyringFile keyring = stored(SweepFixture.keyring(0, NOW));
    byte[] before = Files.readAllBytes(file);

    assertThatThrownBy(() -> operations().run(keyring, settings("ABCDEFGHIJKLMNOP", "", "")))
      .hasMessage("keynest.keyring.rotate refused: the code does not match. A code works once, and only until the "
        + "next keyring operation; remove the setting, or start with keynest.keyring.rotate=request for a new code");
    assertThat(Files.readAllBytes(file)).isEqualTo(before);
  }

  @Test
  void aBackedUpRotationNeedsOneCodeAndRefusesAnAcknowledgement() {
    KeyringFile keyring = stored(SweepFixture.keyring(0, NOW));
    // An acknowledgement file left from an earlier request goes away.
    new KeyringCodeFiles(directory).issue(KeyringCodes.Action.ROTATE_UNBACKED, KeyringCodes.ALL, keyring.epoch(),
      keyring.counter(), "ABCDEFGHIJKLMNOP");

    assertThatThrownBy(() -> operations().run(keyring, settings("request", "", "")))
      .isInstanceOf(KeyringOperations.CodeIssued.class).hasMessageNotContaining("No confirmed backup");
    assertThat(codeFile("rotate-unbacked")).doesNotExist();
    String rotate = code("rotate");
    assertThatThrownBy(() -> operations().run(reopen(), settings(rotate, "ABCDEFGHIJKLMNOP", "")))
      .hasMessageStartingWith("keynest.keyring.rotate-unbacked refused: a confirmed backup holds");

    KeyringFile rotated = operations().run(reopen(), settings(rotate, "", ""));
    assertThat(rotated.counter()).isEqualTo(1);
    assertThat(rotated.pendingKeyBackedUp()).isFalse();
  }

  @Test
  void aBackupConfirmationIsCountedAndCoversThePendingKey(CapturedOutput output) {
    KeyringFile keyring = stored(SweepFixture.keyring(4, null));

    assertThatThrownBy(() -> operations().run(keyring, settings("", "", "request")))
      .isInstanceOf(KeyringOperations.CodeIssued.class).hasMessageContaining(codeFile("backup-confirmed").toString());
    String code = code("backup-confirmed");
    assertThatThrownBy(() -> operations().run(reopen(), settings("", "", "ZZZZZZZZZZZZZZZZ")))
      .hasMessageStartingWith("keynest.keyring.backup-confirmed refused: the code does not match");

    KeyringFile confirmed = operations().run(reopen(), settings("", "", code));

    assertThat(confirmed.counter()).isEqualTo(5);
    assertThat(confirmed.lastBackup()).contains(NOW);
    assertThat(confirmed.pendingKeyBackedUp()).isTrue();
    assertThat(reopen().lastBackup()).contains(NOW);
    assertThat(codeFile("backup-confirmed")).doesNotExist();
    assertThat(output.getAll()).contains("Backup of the Keynest state directory confirmed").doesNotContain(code);
    assertThatThrownBy(() -> operations().run(reopen(), settings("", "", code)))
      .hasMessageStartingWith("keynest.keyring.backup-confirmed refused");
  }

  @Test
  void codeFilesFromAnEarlierOperationAreDeletedAtStartup() {
    KeyringFile keyring = stored(SweepFixture.keyring(2, null));
    var codes = new KeyringCodeFiles(directory);
    codes.issue(KeyringCodes.Action.ROTATE, KeyringCodes.ALL, keyring.epoch(), 1, "ABCDEFGHIJKLMNOP");
    codes.issue(KeyringCodes.Action.BACKUP_CONFIRMED, KeyringCodes.ALL, keyring.epoch(), 2, "ABCDEFGHIJKLMNOP");

    operations().run(keyring, settings("", "", ""));

    assertThat(codeFile("rotate")).doesNotExist();
    assertThat(codeFile("backup-confirmed")).exists();
  }

  @Test
  void anActionDeletesTheCodeFilesItMadeStale() {
    KeyringFile keyring = stored(SweepFixture.keyring(2, null));
    assertThatThrownBy(() -> operations().run(keyring, settings("", "", "request")))
      .isInstanceOf(KeyringOperations.CodeIssued.class);
    String backup = code("backup-confirmed");
    requestRotation(reopen());
    String rotate = code("rotate");
    String unbacked = code("rotate-unbacked");

    operations().run(reopen(), settings(rotate, unbacked, ""));

    assertThat(codeFile("backup-confirmed")).as("its code no longer matches").doesNotExist();
    assertThatThrownBy(() -> operations().run(reopen(), settings("", "", backup)))
      .hasMessageStartingWith("keynest.keyring.backup-confirmed refused");
  }

  @Test
  void retiredKeyBytesAreRemovedAfterRetentionUnlessStillNeeded() {
    MasterKey old = SweepFixture.master(MasterKeyState.RETIRED, NOW.minus(YEAR));
    MasterKey recent = SweepFixture.master(MasterKeyState.RETIRED, NOW.minus(YEAR).plusSeconds(1));
    MasterKey stuck = SweepFixture.master(MasterKeyState.RETIRED, NOW.minus(YEAR).minusSeconds(1));
    KeyringFile keyring = stored(SweepFixture.keyring(3, null, old, recent, stuck));
    String unreadable = db.store(stuck);
    db.jdbc.update("UPDATE user_data_keys SET user_id = ? WHERE data_key_id = ?", java.util.UUID.randomUUID(),
      unreadable);

    KeyringFile after = operations().run(keyring, settings("", "", ""));

    assertThat(key(after, old.id()).hasKeyBytes()).isFalse();
    assertThat(key(after, old.id()).state()).isEqualTo(MasterKeyState.RETIRED);
    assertThat(key(after, old.id()).since()).isEqualTo(NOW.minus(YEAR));
    assertThat(key(after, recent.id()).hasKeyBytes()).isTrue();
    assertThat(key(after, stuck.id()).hasKeyBytes()).as("a stored data key still names it").isTrue();
    assertThat(key(after, stuck.id()).state()).isEqualTo(MasterKeyState.RETIRING);
    assertThat(after.counter()).as("housekeeping counts no operation").isEqualTo(3);
    assertThat(reopen().encode()).isEqualTo(after.encode());
  }

  @Test
  void restoredRowsUnderARetiredKeyAreRewrappedAndTheKeyStaysRetired() {
    MasterKey retired = SweepFixture.master(MasterKeyState.RETIRED, NOW.minusSeconds(60));
    KeyringFile keyring = stored(SweepFixture.keyring(3, null, retired));
    String restored = db.store(retired);

    KeyringFile after = operations().run(keyring, settings("", "", ""));

    assertThat(db.wrappingKeyId(restored)).isEqualTo(after.active().id());
    assertThat(key(after, retired.id()).state()).isEqualTo(MasterKeyState.RETIRED);
    assertThat(key(after, retired.id()).hasKeyBytes()).isTrue();
  }

  @Test
  void aRetiringKeyStaysUntilEveryDataKeyMoves() {
    MasterKey retiring = SweepFixture.master(MasterKeyState.RETIRING, NOW.minusSeconds(60));
    KeyringFile keyring = stored(SweepFixture.keyring(3, null, retiring));
    String bad = db.store(retiring);
    db.jdbc.update("UPDATE user_data_keys SET user_id = ? WHERE data_key_id = ?", java.util.UUID.randomUUID(), bad);

    KeyringFile after = operations().run(keyring, settings("", "", ""));

    assertThat(key(after, retiring.id()).state()).isEqualTo(MasterKeyState.RETIRING);
    db.jdbc.update("DELETE FROM user_data_keys WHERE data_key_id = ?", bad);
    KeyringFile later = operations().run(reopen(), settings("", "", ""));
    assertThat(key(later, retiring.id()).state()).isEqualTo(MasterKeyState.RETIRED);
    assertThat(key(later, retiring.id()).since()).isEqualTo(NOW);
  }

  @Test
  void aRowUnderTheActiveKeyThatDoesNotUnwrapIsLoggedAndKeepsOlderKeysRetiring(CapturedOutput output) {
    MasterKey retiring = SweepFixture.master(MasterKeyState.RETIRING, NOW.minusSeconds(60));
    KeyringFile keyring = stored(SweepFixture.keyring(3, null, retiring));
    String bad = db.store(keyring.active());
    db.jdbc.update("UPDATE user_data_keys SET user_id = ? WHERE data_key_id = ?", java.util.UUID.randomUUID(), bad);

    KeyringFile after = operations().run(keyring, settings("", "", ""));

    assertThat(key(after, retiring.id()).state()).isEqualTo(MasterKeyState.RETIRING);
    assertThat(output.getAll()).contains("1 data keys name the active master key but do not unwrap with it");
  }

  @Test
  void aRetiredKeyThatIsNotAKeyringMasterKeyKeepsItsBytesAfterRetention() {
    byte[] bytes = new byte[32];
    new SecureRandom().nextBytes(bytes);
    MasterKey legacy = new MasterKey("vault-v1", MasterKeyState.RETIRED, false, NOW.minus(YEAR.multipliedBy(3)),
      NOW.minus(YEAR.multipliedBy(2)), bytes);
    KeyringFile keyring = stored(SweepFixture.keyring(3, null, legacy));

    KeyringFile after = operations().run(keyring, settings("", "", ""));

    assertThat(key(after, "vault-v1").hasKeyBytes()).as("it may still seal items").isTrue();
  }

  @Test
  void aFullKeyringRefusesARotationWithAClearMessage() {
    MasterKey[] retired = new MasterKey[KeyringFile.MAX_KEYS - 2];
    for (int i = 0; i < retired.length; i++)
      retired[i] = SweepFixture.master(MasterKeyState.RETIRED, NOW.minusSeconds(60));
    KeyringFile keyring = stored(SweepFixture.keyring(3, NOW, retired));

    assertThatThrownBy(() -> operations().run(keyring, settings("request", "", "")))
      .isInstanceOf(IllegalStateException.class).isNotInstanceOf(KeyringOperations.CodeIssued.class)
      .hasMessageContaining("already holds " + KeyringFile.MAX_KEYS + " master keys");
    assertThat(codeFile("rotate")).doesNotExist();
  }

  @Test
  void aShortRetentionIsWarnedAboutAtStartup(CapturedOutput output) {
    KeyringFile keyring = stored(SweepFixture.keyring(0, null));

    operations().run(keyring, new KeyringOperations.Settings("", "", "", Duration.ofDays(30)));

    assertThat(output.getAll()).contains("retired-retention is PT720H, shorter than the default of 365 days");
  }

  @Test
  void theSettingsNeverShowTheirCodes() {
    KeyringOperations.Settings settings = new KeyringOperations.Settings("ABCDEFGHIJKLMNOP", "QRSTUVWXYZ234567", "",
      YEAR);

    assertThat(settings.toString()).doesNotContain("ABCDEFGHIJKLMNOP").doesNotContain("QRSTUVWXYZ234567")
      .contains("rotate=code").contains("backupConfirmed=unset");
    assertThat(new KeyringOperations.Settings("request", "", "", YEAR).toString()).contains("rotate=request");
  }

  @Test
  void aDataKeyRotationWithoutADataKeyTableIsRefused() {
    KeyringFile keyring = stored(SweepFixture.keyring(0, NOW));

    assertThatThrownBy(() -> operations().run(keyring, dataKeySettings("request", KeyringCodes.ALL)))
      .hasMessage("keynest.keyring.rotate-data-keys refused: no data key table");
    assertThat(codeFile("rotate-data-keys")).doesNotExist();
  }

  @Test
  void aDataKeyRotationCodeWorksOnlyForTheScopeItWasRequestedFor(CapturedOutput output) {
    KeyringFile keyring = stored(SweepFixture.keyring(0, NOW));
    FakeDataKeys dataKeys = new FakeDataKeys(3);

    assertThatThrownBy(() -> operations(dataKeys).run(keyring, dataKeySettings("request", USER)))
      .isInstanceOf(KeyringOperations.CodeIssued.class).hasMessageContaining("keynest.keyring.scope=" + USER);
    String forUser = code("rotate-data-keys");
    // A second request for another scope replaces the file; the first code still works for its own scope.
    assertThatThrownBy(() -> operations(dataKeys).run(reopen(), dataKeySettings("request", KeyringCodes.ALL)))
      .isInstanceOf(KeyringOperations.CodeIssued.class);
    String forAll = code("rotate-data-keys");
    assertThat(forAll).isNotEqualTo(forUser);

    assertThatThrownBy(() -> operations(dataKeys).run(reopen(), dataKeySettings(forUser, KeyringCodes.ALL)))
      .hasMessageStartingWith("keynest.keyring.rotate-data-keys refused: the code does not match");
    assertThat(dataKeys.retired).isEmpty();

    operations(dataKeys).run(reopen(), dataKeySettings(forUser.toLowerCase(), USER.toUpperCase()));

    assertThat(dataKeys.retired).containsExactly(USER);
    assertThat(reopen().counter()).isEqualTo(1);
    assertThat(codeFile("rotate-data-keys")).doesNotExist();
    assertThat(output.getAll()).contains("Data keys rotated for user " + USER + ": 3 active data keys are retiring.")
      .doesNotContain(forUser).doesNotContain(forAll);
  }

  @Test
  void aDataKeyRotationWhoseKeyringWriteFailsLeavesTheKeysRetiringAndTheCodeValid() throws IOException {
    KeyringFile keyring = stored(SweepFixture.keyring(0, NOW));
    FakeDataKeys dataKeys = new FakeDataKeys(2);
    assertThatThrownBy(() -> operations(dataKeys).run(keyring, dataKeySettings("request", KeyringCodes.ALL)))
      .isInstanceOf(KeyringOperations.CodeIssued.class);
    String code = code("rotate-data-keys");
    // A non-empty directory in place of the keyring file makes the atomic replace fail, even for root.
    KeyringFile current = reopen();
    byte[] bytes = Files.readAllBytes(file);
    Files.delete(file);
    Path blocker = Files.createFile(Files.createDirectory(file).resolve("blocker"));
    try {
      assertThatThrownBy(() -> operations(dataKeys).run(current, dataKeySettings(code, KeyringCodes.ALL)))
        .isInstanceOf(RuntimeException.class);
    } finally {
      Files.delete(blocker);
      Files.delete(file);
      Files.write(file, bytes);
      Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
    }
    // The database step ran first; the keyring did not count the operation, so the code still works for a retry.
    assertThat(dataKeys.retired).containsExactly(KeyringCodes.ALL);
    assertThat(reopen().counter()).isZero();
    assertThat(codeFile("rotate-data-keys")).exists();

    operations(dataKeys).run(reopen(), dataKeySettings(code, KeyringCodes.ALL));

    assertThat(dataKeys.retired).containsExactly(KeyringCodes.ALL, KeyringCodes.ALL);
    assertThat(reopen().counter()).isEqualTo(1);
  }

  /** Counts and retires nothing real; records the scopes retired. */
  private static final class FakeDataKeys implements KeyringOperations.DataKeyRotation {
    private final long active;
    private final java.util.List<String> retired = new java.util.ArrayList<>();

    FakeDataKeys(long active) {
      this.active = active;
    }

    @Override
    public long count(String scope) {
      return active;
    }

    @Override
    public int retire(String scope, java.time.Instant now) {
      retired.add(scope);
      return retired.size() == 1 ? (int) active : 0;
    }
  }

  private KeyringOperations operations(KeyringOperations.DataKeyRotation dataKeys) {
    return new KeyringOperations(directory, file, db.sweep(2), dataKeys, new SecureRandom(),
      Clock.fixed(NOW, ZoneOffset.UTC));
  }

  private static KeyringOperations.Settings dataKeySettings(String rotateDataKeys, String scope) {
    return new KeyringOperations.Settings("", "", "", rotateDataKeys, scope, YEAR);
  }

  private KeyringOperations operations() {
    return new KeyringOperations(directory, file, db.sweep(2), new SecureRandom(), Clock.fixed(NOW, ZoneOffset.UTC));
  }

  private static KeyringOperations.Settings settings(String rotate, String unbacked, String backup) {
    return new KeyringOperations.Settings(rotate, unbacked, backup, YEAR);
  }

  private KeyringFile stored(KeyringFile keyring) {
    KeyringBootstrap.write(directory, file, keyring);
    return keyring;
  }

  private KeyringFile reopen() {
    return KeyringFile.decode(directory.read(file, KeyringFile.MAX_FILE_BYTES));
  }

  private void requestRotation(KeyringFile keyring) {
    assertThatThrownBy(() -> operations().run(keyring, settings("request", "", "")))
      .isInstanceOf(KeyringOperations.CodeIssued.class);
  }

  private Path codeFile(String action) {
    return file.getParent().resolve("codes").resolve(action + ".code");
  }

  private String code(String action) {
    try {
      Matcher matcher = CODE_LINE.matcher(Files.readString(codeFile(action)));
      assertThat(matcher.find()).isTrue();
      return matcher.group(1);
    } catch (IOException e) {
      throw new AssertionError(e);
    }
  }

  private static MasterKey key(KeyringFile keyring, String id) {
    return keyring.keys().stream().filter(key -> key.id().equals(id)).findFirst().orElseThrow();
  }

  private static String mode(Path path) throws IOException {
    return PosixFilePermissions.toString(Files.getPosixFilePermissions(path));
  }
}
