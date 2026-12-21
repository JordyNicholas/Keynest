package dev.keynest.manager.keyring;

import dev.keynest.manager.state.StateDirectory;
import dev.keynest.manager.state.StateDirectoryLocation;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.health.contributor.Status;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** ADR-0033 §5, T12: the warning when no backup of the state directory is confirmed within the window. */
@ExtendWith(OutputCaptureExtension.class)
class KeyringBackupReminderTest {

  /** Forty days after the fixture's keys were made, so the active key is older than every backup below. */
  private static final Instant NOW = SweepFixture.NOW.plus(Duration.ofDays(40));
  private static final Duration THIRTY_DAYS = Duration.ofDays(30);
  private static final String WARNING = "No backup of the state directory has been confirmed";

  @TempDir
  Path temp;
  private StateDirectory directory;

  @BeforeEach
  void open() throws IOException {
    Path state = Files.createDirectory(temp.resolve("state"));
    Files.setPosixFilePermissions(state, PosixFilePermissions.fromString("rwx------"));
    directory = StateDirectory.open(new StateDirectoryLocation(state, false));
  }

  @AfterEach
  void close() {
    directory.close();
  }

  @Test
  void aKeyringThatWasNeverBackedUpIsDueAndWarnsOnce(CapturedOutput output) {
    try (KeyringRuntime runtime = runtime((Instant) null)) {
      KeyringBackupReminder reminder = new KeyringBackupReminder(runtime, at(NOW), THIRTY_DAYS);

      assertThat(reminder.check()).isTrue();
      assertThat(reminder.health().getStatus()).isEqualTo(KeyringBackupReminder.BACKUP_DUE);
      assertThat(reminder.health().getDetails()).isEmpty();
      assertThat(output.getOut().split(WARNING, -1)).as("one warning").hasSize(2);
      assertThat(output).contains(WARNING + " ever").contains("KEYNEST_KEYRING_BACKUP_CONFIRMED=request");
    }
  }

  @Test
  void aRecentBackupIsUpAndTheWarningStartsWhenTheWindowEnds(CapturedOutput output) {
    Instant confirmed = NOW.minus(THIRTY_DAYS).plusSeconds(1);
    try (KeyringRuntime runtime = runtime(confirmed)) {
      assertThat(new KeyringBackupReminder(runtime, at(NOW), THIRTY_DAYS).health().getStatus()).isEqualTo(Status.UP);
      assertThat(output).doesNotContain(WARNING);

      KeyringBackupReminder later = new KeyringBackupReminder(runtime, at(NOW.plusSeconds(1)), THIRTY_DAYS);
      assertThat(later.health().getStatus()).isEqualTo(KeyringBackupReminder.BACKUP_DUE);
      assertThat(output).contains(WARNING + " since " + confirmed).contains("warning after 30 days");
    }
  }

  @Test
  void oneRunningReminderWarnsOnceWhenTheWindowEnds(CapturedOutput output) {
    Instant confirmed = NOW.minus(THIRTY_DAYS).plusSeconds(1);
    MovingClock clock = new MovingClock(NOW);
    try (KeyringRuntime runtime = runtime(confirmed)) {
      KeyringBackupReminder reminder = new KeyringBackupReminder(runtime, clock, THIRTY_DAYS);
      assertThat(reminder.health().getStatus()).isEqualTo(Status.UP);

      clock.now = NOW.plusSeconds(1);
      reminder.hourly();
      assertThat(reminder.health().getStatus()).isEqualTo(KeyringBackupReminder.BACKUP_DUE);
      reminder.hourly();
      assertThat(output.getOut().split(WARNING, -1)).as("one warning").hasSize(2);
    }
  }

  @Test
  void aKeyNoConfirmedBackupHoldsMakesABackupDue(CapturedOutput output) {
    Instant confirmed = NOW.minus(Duration.ofDays(2));
    KeyringFile compromised = SweepFixture.keyring(1, confirmed).afterCompromise(new SecureRandom(),
      NOW.minus(Duration.ofDays(1)));
    try (KeyringRuntime runtime = runtime(compromised)) {
      assertThat(new KeyringBackupReminder(runtime, at(NOW), THIRTY_DAYS).check()).isTrue();
      assertThat(output)
        .contains("No backup of the state directory confirmed since " + confirmed + " holds the active master key");
    }
  }

  @Test
  void aConfirmationLaterThanTheClockIsNotTrusted(CapturedOutput output) {
    try (KeyringRuntime runtime = runtime(NOW.plusSeconds(60))) {
      assertThat(new KeyringBackupReminder(runtime, at(NOW), THIRTY_DAYS).check()).isTrue();
      assertThat(output).contains("later than the clock");
    }
  }

  @Test
  void theWindowFollowsTheSetting() {
    Instant confirmed = NOW.minus(Duration.ofDays(8));
    try (KeyringRuntime runtime = runtime(confirmed)) {
      assertThat(new KeyringBackupReminder(runtime, at(NOW), Duration.ofDays(7)).check()).isTrue();
      assertThat(new KeyringBackupReminder(runtime, at(NOW), Duration.ofDays(9)).check()).isFalse();
    }
  }

  @Test
  void withTheKeyringOffThereIsNoStateDirectoryToBackUp(CapturedOutput output) {
    try (KeyringRuntime runtime = KeyringRuntime.off(new LegacyVaultKey("vault-key", new byte[32]))) {
      KeyringBackupReminder reminder = new KeyringBackupReminder(runtime, at(NOW), THIRTY_DAYS);
      assertThat(reminder.health().getStatus()).isEqualTo(Status.UP);
      assertThat(output).doesNotContain(WARNING);
    }
  }

  @Test
  void theWindowMustBePositive() {
    try (KeyringRuntime runtime = runtime((Instant) null)) {
      assertThatThrownBy(() -> new KeyringBackupReminder(runtime, at(NOW), Duration.ZERO))
        .isInstanceOf(IllegalArgumentException.class);
    }
  }

  private KeyringRuntime runtime(Instant lastBackup) {
    return runtime(SweepFixture.keyring(1, lastBackup));
  }

  private KeyringRuntime runtime(KeyringFile keyring) {
    Path file = directory.subdirectory(KeyringFile.DIRECTORY).resolve(KeyringFile.FILE_NAME);
    return KeyringRuntime.on(directory, new KeyringBootstrap.Result(keyring, file, false), true);
  }

  private static Clock at(Instant instant) {
    return Clock.fixed(instant, ZoneOffset.UTC);
  }

  private static final class MovingClock extends Clock {

    private volatile Instant now;

    MovingClock(Instant now) {
      this.now = now;
    }

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return now;
    }
  }
}
