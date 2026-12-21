package dev.keynest.manager.keyring;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.boot.health.contributor.Status;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * ADR-0033 §5, T12: warns when no backup of the state directory has been confirmed within
 * {@code keynest.keyring.backup-warning-after}. The state directory holds the master keys, so a lost directory with no
 * backup loses every Vault item; the confirmation is the one ADR-0026 §3 already records for scheduled rotation
 * ({@code keynest.keyring.backup-confirmed}).
 *
 * <p>It logs a warning at startup and once each time the warning starts again while the API runs, and reports
 * {@link #BACKUP_DUE} in {@code /actuator/health/backup}. That status ranks below UP, so neither the aggregate health
 * nor readiness changes. With the keyring off there is no state directory, and it always reports UP.
 */
public final class KeyringBackupReminder implements HealthIndicator {

  /** The status the backup group reports while a backup is due. */
  public static final Status BACKUP_DUE = new Status("BACKUP_DUE");

  private static final Logger LOG = LoggerFactory.getLogger(KeyringBackupReminder.class);

  private final KeyringRuntime runtime;
  private final Clock clock;
  private final Duration after;
  private final AtomicBoolean warned = new AtomicBoolean();

  KeyringBackupReminder(KeyringRuntime runtime, Clock clock, Duration after) {
    this.runtime = Objects.requireNonNull(runtime, "runtime");
    this.clock = Objects.requireNonNull(clock, "clock");
    this.after = Objects.requireNonNull(after, "after");
    if (after.isNegative() || after.isZero())
      throw new IllegalArgumentException("after must be positive");
  }

  /**
   * Whether a backup is due now, logging a warning when the warning starts. Called at startup and by each health
   * check.
   */
  boolean check() {
    Optional<KeyringFile> keyring = runtime.keyring();
    if (keyring.isEmpty())
      return false;
    Optional<Instant> last = keyring.get().lastBackup();
    boolean due = last.isEmpty() || !last.get().plus(after).isAfter(clock.instant());
    if (!due) {
      warned.set(false);
      return false;
    }
    if (warned.compareAndSet(false, true)) {
      String since = last.map(at -> "since " + at).orElse("ever");
      LOG.warn(
        "No backup of the state directory has been confirmed {} (warning after {} days). The state directory "
          + "holds the master keys: without a backup, losing it loses every Vault item. Back it up, then record the "
          + "backup with KEYNEST_KEYRING_BACKUP_CONFIRMED=request and the code it writes (docs/operators/keyring.md).",
        since, after.toDays());
    }
    return true;
  }

  @Override
  public Health health() {
    return check() ? Health.status(BACKUP_DUE).build() : Health.up().build();
  }
}
