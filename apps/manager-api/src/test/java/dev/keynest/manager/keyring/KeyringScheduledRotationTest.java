package dev.keynest.manager.keyring;

import dev.keynest.manager.security.SecurityEventLogger;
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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static dev.keynest.manager.keyring.SweepFixture.NOW;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** ADR-0026 §3, scheduled master key rotation in the running API, against a real state directory. */
@ExtendWith(OutputCaptureExtension.class)
class KeyringScheduledRotationTest {

  private static final String CODE = "ABCDEFGHIJKLMNOP";
  private static final String SKIPPED = "Scheduled master key rotation skipped: no confirmed backup of the Keynest state "
    + "directory holds the master key it would activate.";

  @TempDir
  Path temp;
  private StateDirectory directory;
  private Path file;
  private final SweepFixture db = new SweepFixture();
  private final KeyringJobLock jobs = new KeyringJobLock();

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
  void withoutAConfirmedBackupEveryRunIsSkippedWithAWarningAndChangesNothing(CapturedOutput output) {
    KeyringFile keyring = stored(SweepFixture.keyring(0, null));
    KeyringHolder holder = new KeyringHolder(keyring);
    String data = db.store(keyring.active());
    byte[] before = directory.read(file, KeyringFile.MAX_FILE_BYTES);

    assertThat(rotation(holder).run()).isEqualTo(KeyringScheduledRotation.Result.NO_CONFIRMED_BACKUP);
    assertThat(rotation(holder).run()).isEqualTo(KeyringScheduledRotation.Result.NO_CONFIRMED_BACKUP);

    assertThat(holder.current()).isSameAs(keyring);
    assertThat(keyring.active().keyCopy()).isNotEqualTo(new byte[32]);
    assertThat(directory.read(file, KeyringFile.MAX_FILE_BYTES)).isEqualTo(before);
    assertThat(db.wrappingKeyId(data)).isEqualTo(keyring.active().id());
    assertThat(occurrences(output.getAll(), SKIPPED)).as("every skipped run warns").isEqualTo(2);
    assertThat(occurrences(output.getAll(), "action=KEYRING_ROTATION_SCHEDULED outcome=REJECTED http_status=0"))
      .isEqualTo(2);
  }

  @Test
  void inUnlockModeTheRotatedFileStaysLockedUnderTheSameSaltWithoutTheSecret() {
    KeyringBackupFile format = new KeyringBackupFile(new dev.keynest.seal.KeynestSeal(), KeyringBackupFileTest.FAST,
      KeyringBackupFile.UNLOCK);
    char[] secret = "Synthetic unlock secret for rotation".toCharArray();
    try (KeyringFileCodec codec = KeyringFileCodec.passphrase(format, secret, new SecureRandom())) {
      KeyringFile keyring = SweepFixture.keyring(4, NOW.minusSeconds(60));
      KeyringBootstrap.write(directory, file, keyring, codec);
      byte[] before = directory.read(file, KeyringBackupFile.MAX_FILE_BYTES);
      // The secret derived its key at the first write and is gone: the rotation must not need it again.
      assertThat(new String(secret)).isEqualTo("\0".repeat(secret.length));
      db.store(keyring.active());
      KeyringHolder holder = new KeyringHolder(keyring);
      var operations = KeyringOperations.running(directory, file, codec, holder, db.sweep(2), new SecureRandom(),
        Clock.fixed(NOW, ZoneOffset.UTC));
      var rotation = new KeyringScheduledRotation(holder, operations, jobs, new SecurityEventLogger(),
        Duration.ofSeconds(10));

      assertThat(rotation.run()).isEqualTo(KeyringScheduledRotation.Result.ROTATED);

      byte[] after = directory.read(file, KeyringBackupFile.MAX_FILE_BYTES);
      assertThat(KeyringBackupFile.mode(after)).isEqualTo(KeyringBackupFile.MODE_UNLOCK);
      assertThat(Arrays.copyOfRange(after, 22, 38)).isEqualTo(Arrays.copyOfRange(before, 22, 38));
      assertThat(codec.decode(after).encode()).isEqualTo(holder.current().encode());
      assertThatThrownBy(() -> KeyringFileCodec.plain().decode(after)).hasMessage(KeyringFileCodec.LOCKED_FILE);
    }
  }

  @Test
  void aBackupConfirmedBeforeThePendingKeyDoesNotOpenTheGate() {
    // The pending key in the fixture dates from an hour before NOW; this backup is older.
    KeyringFile keyring = stored(SweepFixture.keyring(0, NOW.minusSeconds(7200)));
    assertThat(rotation(new KeyringHolder(keyring)).run())
      .isEqualTo(KeyringScheduledRotation.Result.NO_CONFIRMED_BACKUP);
  }

  @Test
  void withAConfirmedBackupItRotatesRewrapsRetiresAndWaitsForTheNextBackup(CapturedOutput output) {
    KeyringFile keyring = stored(SweepFixture.keyring(4, NOW.minusSeconds(60)));
    String oldActive = keyring.active().id();
    String pending = keyring.pending().id();
    List<String> data = new ArrayList<>();
    for (int i = 0; i < 5; i++)
      data.add(db.store(keyring.active()));
    new KeyringCodeFiles(directory).issue(KeyringCodes.Action.ROTATE, KeyringCodes.ALL, keyring.epoch(), 4, CODE);
    KeyringHolder holder = new KeyringHolder(keyring);

    assertThat(rotation(holder).run()).isEqualTo(KeyringScheduledRotation.Result.ROTATED);

    KeyringFile rotated = holder.current();
    assertThat(rotated.active().id()).isEqualTo(pending);
    assertThat(rotated.counter()).isEqualTo(5);
    assertThat(rotated.pending().id()).isNotIn(oldActive, pending);
    assertThat(rotated.keys()).filteredOn(key -> key.id().equals(oldActive)).singleElement().satisfies(key -> {
      assertThat(key.state()).isEqualTo(MasterKeyState.RETIRED);
      assertThat(key.hasKeyBytes()).isTrue();
    });
    for (String id : data) {
      assertThat(db.wrappingKeyId(id)).isEqualTo(pending);
      assertThat(db.unwrapWith(id, rotated.active())).isEqualTo(SweepFixture.dataKey(id));
    }
    assertThat(KeyringFile.decode(directory.read(file, KeyringFile.MAX_FILE_BYTES)).encode())
      .isEqualTo(rotated.encode());
    assertThat(keyring.active().keyCopy()).as("the replaced keyring is cleared").containsOnly(0);
    assertThat(file.getParent().resolve("codes").resolve("rotate.code")).as("a code for the old counter is gone")
      .doesNotExist();
    assertThat(output.getAll())
      .contains("Master key rotated on schedule: " + pending + " is active and " + oldActive + " is retiring")
      .contains("Re-wrapped 5 data keys under the active master key " + pending + ".")
      .contains("action=KEYRING_ROTATION_SCHEDULED outcome=SUCCESS http_status=0").doesNotContain(CODE);

    // The backup confirmed before this rotation does not hold the new pending key: the next run waits for a new one.
    assertThat(rotation(holder).run()).isEqualTo(KeyringScheduledRotation.Result.NO_CONFIRMED_BACKUP);
    assertThat(holder.current()).isSameAs(rotated);
  }

  @Test
  void aFullKeyringFileIsSkipped(CapturedOutput output) {
    MasterKey[] retired = new MasterKey[KeyringFile.MAX_KEYS - 2];
    for (int i = 0; i < retired.length; i++)
      retired[i] = SweepFixture.master(MasterKeyState.RETIRED, NOW.minusSeconds(86_400));
    KeyringFile keyring = stored(SweepFixture.keyring(0, NOW.minusSeconds(60), retired));
    KeyringHolder holder = new KeyringHolder(keyring);

    assertThat(rotation(holder).run()).isEqualTo(KeyringScheduledRotation.Result.KEYRING_FULL);
    assertThat(holder.current()).isSameAs(keyring);
    assertThat(output.getAll()).contains("Scheduled master key rotation skipped: the keyring file already holds 64")
      .contains("action=KEYRING_ROTATION_SCHEDULED outcome=REJECTED http_status=0");
  }

  @Test
  void itWaitsForARunningBatchJobAndSkipsWhenTheJobKeepsRunning(CapturedOutput output) throws Exception {
    KeyringFile keyring = stored(SweepFixture.keyring(0, NOW.minusSeconds(60)));
    KeyringHolder holder = new KeyringHolder(keyring);
    CountDownLatch held = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    Thread batch = new Thread(() -> {
      jobs.tryLock();
      held.countDown();
      try {
        release.await(10, TimeUnit.SECONDS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      } finally {
        jobs.unlock();
      }
    });
    batch.start();
    try {
      assertThat(held.await(10, TimeUnit.SECONDS)).isTrue();
      assertThat(rotation(holder, Duration.ofMillis(100)).run()).isEqualTo(KeyringScheduledRotation.Result.BUSY);
      assertThat(holder.current()).isSameAs(keyring);
      assertThat(output.getAll())
        .contains(
          "Scheduled master key rotation skipped: a keyring migration or data key " + "reseal batch kept running.")
        .contains("action=KEYRING_ROTATION_SCHEDULED outcome=ERROR http_status=0");
    } finally {
      release.countDown();
      batch.join(10_000);
    }
    assertThat(rotation(holder).run()).isEqualTo(KeyringScheduledRotation.Result.ROTATED);
  }

  @Test
  void aRotatedKeyringThatCannotBeWrittenChangesNothing(CapturedOutput output) throws IOException {
    KeyringFile keyring = stored(SweepFixture.keyring(0, NOW.minusSeconds(60)));
    String data = db.store(keyring.active());
    KeyringHolder holder = new KeyringHolder(keyring);
    byte[] before = directory.read(file, KeyringFile.MAX_FILE_BYTES);
    // Tests may run as root, so a mode does not stop the write: a non-empty directory in the file's place does.
    Files.delete(file);
    Files.createDirectories(file.resolve("blocked"));
    try {
      assertThat(rotation(holder).run()).isEqualTo(KeyringScheduledRotation.Result.FAILED);
    } finally {
      Files.delete(file.resolve("blocked"));
      Files.delete(file);
      Files.write(file, before);
      Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
    }
    assertThat(holder.current()).isSameAs(keyring);
    assertThat(keyring.active().keyCopy()).as("the key in use is not cleared").isNotEqualTo(new byte[32]);
    assertThat(db.wrappingKeyId(data)).isEqualTo(keyring.active().id());
    assertThat(output.getAll())
      .contains("Scheduled master key rotation failed before the new keyring was written; the current master key "
        + "stays active.")
      .contains("action=KEYRING_ROTATION_SCHEDULED outcome=ERROR http_status=0");
    assertThat(jobs.tryLock()).as("the job lock is released").isTrue();
    jobs.unlock();
  }

  @Test
  void aRewrapThatFailsAfterTheRotationKeepsTheNewKeyringInUse(CapturedOutput output) {
    KeyringFile keyring = stored(SweepFixture.keyring(0, NOW.minusSeconds(60)));
    String pending = keyring.pending().id();
    db.store(keyring.active());
    db.jdbc.execute("DROP TABLE user_data_keys");
    KeyringHolder holder = new KeyringHolder(keyring);

    assertThat(rotation(holder).run()).isEqualTo(KeyringScheduledRotation.Result.ROTATED);

    KeyringFile rotated = holder.current();
    assertThat(rotated.active().id()).isEqualTo(pending);
    assertThat(rotated.active().keyCopy()).as("the keyring in use is not cleared").isNotEqualTo(new byte[32]);
    assertThat(rotated.keys()).filteredOn(key -> key.state() == MasterKeyState.RETIRING).hasSize(1);
    assertThat(KeyringFile.decode(directory.read(file, KeyringFile.MAX_FILE_BYTES)).encode())
      .isEqualTo(rotated.encode());
    assertThat(output.getAll()).contains("Re-wrapping data keys after the scheduled rotation did not finish");
  }

  @Test
  void aDataKeyWrittenWhileTheRotationStartsDelaysTheSwitchAndIsThenRewrapped() throws Exception {
    KeyringFile keyring = stored(SweepFixture.keyring(0, NOW.minusSeconds(60)));
    String oldActive = keyring.active().id();
    String pending = keyring.pending().id();
    KeyringHolder holder = new KeyringHolder(keyring);
    byte[] before = directory.read(file, KeyringFile.MAX_FILE_BYTES);
    CountDownLatch held = new CountDownLatch(1);
    CountDownLatch commit = new CountDownLatch(1);
    java.util.concurrent.atomic.AtomicReference<String> written = new java.util.concurrent.atomic.AtomicReference<>();
    var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
    try {
      // A vault write, as VaultKeys.forWrite does it: the data key is wrapped under the keyring it holds.
      var write = pool.submit(() -> db.transactions.executeWithoutResult(status -> {
        written.set(db.store(holder.holdUntilTransactionCompletes().active()));
        held.countDown();
        try {
          commit.await(30, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      }));
      assertThat(held.await(10, TimeUnit.SECONDS)).isTrue();
      var run = pool.submit(() -> rotation(holder).run());

      // The rotation waits for the open transaction: the file and the keyring in use are unchanged.
      Thread.sleep(500);
      assertThat(run.isDone()).isFalse();
      assertThat(holder.current()).isSameAs(keyring);
      assertThat(directory.read(file, KeyringFile.MAX_FILE_BYTES)).isEqualTo(before);

      commit.countDown();
      write.get(10, TimeUnit.SECONDS);
      assertThat(run.get(30, TimeUnit.SECONDS)).isEqualTo(KeyringScheduledRotation.Result.ROTATED);
    } finally {
      commit.countDown();
      pool.shutdownNow();
    }
    KeyringFile rotated = holder.current();
    assertThat(rotated.active().id()).isEqualTo(pending);
    assertThat(db.wrappingKeyId(written.get())).as("the committed row is re-wrapped").isEqualTo(pending);
    assertThat(db.unwrapWith(written.get(), rotated.active())).isEqualTo(SweepFixture.dataKey(written.get()));
    assertThat(rotated.keys()).filteredOn(key -> key.id().equals(oldActive)).singleElement()
      .satisfies(key -> assertThat(key.state()).isEqualTo(MasterKeyState.RETIRED));
  }

  @Test
  void codeFilesThatCannotBeDeletedDoNotUndoTheRotation(CapturedOutput output) throws IOException {
    KeyringFile keyring = stored(SweepFixture.keyring(0, NOW.minusSeconds(60)));
    String pending = keyring.pending().id();
    String data = db.store(keyring.active());
    KeyringHolder holder = new KeyringHolder(keyring);
    // A file in the place of the codes directory: listing the code files fails.
    Path codes = file.getParent().resolve("codes");
    if (Files.isDirectory(codes))
      try (var files = Files.list(codes)) {
        for (Path each : files.toList())
          Files.delete(each);
      }
    Files.deleteIfExists(codes);
    Files.write(codes, new byte[]{1});
    try {
      assertThat(rotation(holder).run()).isEqualTo(KeyringScheduledRotation.Result.ROTATED);
    } finally {
      Files.delete(codes);
    }
    KeyringFile rotated = holder.current();
    assertThat(rotated.active().id()).isEqualTo(pending);
    assertThat(db.wrappingKeyId(data)).as("the re-wrap still ran").isEqualTo(pending);
    assertThat(keyring.active().keyCopy()).as("the replaced keyring is cleared").containsOnly(0);
    assertThat(output.getAll()).contains("Could not delete the keyring code files made before this rotation")
      .contains("action=KEYRING_ROTATION_SCHEDULED outcome=SUCCESS http_status=0")
      .doesNotContain("failed before the new keyring was written");
  }

  @Test
  void shutdownWaitsForARunningKeyringJob() throws Exception {
    KeyringHolder holder = new KeyringHolder(stored(SweepFixture.keyring(0, null)));
    CountDownLatch held = new CountDownLatch(1);
    Thread batch = new Thread(() -> {
      jobs.tryLock();
      held.countDown();
      try {
        Thread.sleep(400);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      } finally {
        jobs.unlock();
      }
    });
    batch.start();
    assertThat(held.await(10, TimeUnit.SECONDS)).isTrue();
    long started = System.nanoTime();
    rotation(holder).close();
    assertThat(Duration.ofNanos(System.nanoTime() - started)).isGreaterThanOrEqualTo(Duration.ofMillis(200));
    assertThat(batch.isAlive()).isFalse();
    batch.join(10_000);
  }

  private KeyringScheduledRotation rotation(KeyringHolder holder) {
    return rotation(holder, Duration.ofSeconds(10));
  }

  private KeyringScheduledRotation rotation(KeyringHolder holder, Duration jobWait) {
    var operations = KeyringOperations.running(directory, file, holder, db.sweep(2), new SecureRandom(),
      Clock.fixed(NOW, ZoneOffset.UTC));
    return new KeyringScheduledRotation(holder, operations, jobs, new SecurityEventLogger(), jobWait);
  }

  private KeyringFile stored(KeyringFile keyring) {
    KeyringBootstrap.write(directory, file, keyring);
    return keyring;
  }

  private static int occurrences(String text, String part) {
    int count = 0;
    for (int at = text.indexOf(part); at >= 0; at = text.indexOf(part, at + 1))
      count++;
    return count;
  }
}
