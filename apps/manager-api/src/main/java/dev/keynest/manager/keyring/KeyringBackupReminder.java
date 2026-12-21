package dev.keynest.manager.keyring;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.boot.health.contributor.Status;
import org.springframework.scheduling.annotation.Scheduled;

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
 * <p>It logs a warning at startup, and once when the warning starts while the API runs (checked every hour), and reports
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
   * Whether a backup is due now, logging a warning when the warning starts. Called at startup, by each health check and
   * every hour, so a window that ends while the API runs is logged even when nothing reads the health group.
   *
   * <p>A backup is due when none was ever confirmed, when the last confirmation is older than the window, when the
   * active master key was made after it (the compromise procedure or a rotation without a confirmed backup: no
   * confirmed backup holds that key, the same instant rule as {@link KeyringFile#pendingKeyBackedUp()}), or when it is
   * later than the clock, which then moved back.
   */
  boolean check() {
    Optional<KeyringFile> keyring = runtime.keyring();
    if (keyring.isEmpty())
      return false;
    Instant now = clock.instant();
    Optional<Instant> last = keyring.get().lastBackup();
    String reason = last.isEmpty()
      ? "No backup of the state directory has been confirmed ever"
      : reason(last.get(), keyring.get().active().createdAt(), now);
    if (reason == null) {
      // A confirmation happens only at startup today; the reset keeps the warning right if that ever changes.
      warned.set(false);
      return false;
    }
    if (warned.compareAndSet(false, true))
      LOG.warn(
        "{} (warning after {}). The state directory holds the master keys: without a backup that holds the "
          + "active key, losing it loses every Vault item. Back it up, then record the backup with "
          + "KEYNEST_KEYRING_BACKUP_CONFIRMED=request and the code it writes (docs/operators/keyring.md).",
        reason, window(after));
    return true;
  }

  /** Runs {@link #check()} every hour, so the log shows a window that ends while the API runs. */
  @Scheduled(initialDelayString = "PT1H", fixedDelayString = "PT1H")
  public void hourly() {
    check();
  }

  private String reason(Instant last, Instant activeCreated, Instant now) {
    if (last.isAfter(now))
      return "The last backup of the state directory was confirmed at " + last
        + ", later than the clock, so the clock moved back and the warning cannot rely on that date";
    if (!last.isAfter(activeCreated))
      return "No backup of the state directory confirmed since " + last
        + " holds the active master key, which was made at " + activeCreated;
    if (!last.plus(after).isAfter(now))
      return "No backup of the state directory has been confirmed since " + last;
    return null;
  }

  private static String window(Duration after) {
    long days = after.toDays();
    if (after.equals(Duration.ofDays(days)))
      return days == 1 ? "1 day" : days + " days";
    return after.toHours() + " hours";
  }

  @Override
  public Health health() {
    return check() ? Health.status(BACKUP_DUE).build() : Health.up().build();
  }
}
