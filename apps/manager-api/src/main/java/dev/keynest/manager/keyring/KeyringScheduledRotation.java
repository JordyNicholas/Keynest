package dev.keynest.manager.keyring;

import dev.keynest.manager.security.SecurityEventLogger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

import java.time.Duration;
import java.util.Objects;

/**
 * ADR-0026 §3, scheduled master key rotation: on {@code keynest.keyring.rotation.cron} (default 04:00 on January 1 and
 * July 1, server time), behind the backup gate, while the API runs.
 *
 * <ul>
 * <li>It waits for a running migration or reseal batch ({@link KeyringJobLock}), which then skip their ticks until it is
 * done.</li>
 * <li>A run missed while the server was down is not caught up: the next run follows the schedule.</li>
 * <li>Every run records a {@code KEYRING_ROTATION_SCHEDULED} security event: {@code SUCCESS} when it rotated,
 * {@code REJECTED} when the backup gate or a full keyring file skipped it, {@code ERROR} when it could not run.</li>
 * </ul>
 */
final class KeyringScheduledRotation implements AutoCloseable {

  private static final Logger LOG = LoggerFactory.getLogger(KeyringScheduledRotation.class);

  /** The default schedule: 04:00 on January 1 and July 1, server time (ADR-0026 §3). */
  static final String DEFAULT_CRON = "0 0 4 1 1,7 *";

  /** How long a run waits for a running migration or reseal batch. */
  static final Duration JOB_WAIT = Duration.ofMinutes(5);

  /** How long shutdown waits for a running rotation or batch job before the keyring is cleared. */
  static final Duration SHUTDOWN_WAIT = Duration.ofMinutes(2);

  /** What one run did. */
  enum Result {
    ROTATED, NO_CONFIRMED_BACKUP, KEYRING_FULL,
    /** Another keyring job kept running for the whole wait. */
    BUSY,
    /** The rotated keyring could not be written, so nothing changed. */
    FAILED
  }

  private final KeyringHolder holder;
  private final KeyringOperations operations;
  private final KeyringJobLock jobs;
  private final SecurityEventLogger events;
  private final Duration jobWait;

  KeyringScheduledRotation(KeyringHolder holder, KeyringOperations operations, KeyringJobLock jobs,
    SecurityEventLogger events, Duration jobWait) {
    this.holder = Objects.requireNonNull(holder, "holder");
    this.operations = Objects.requireNonNull(operations, "operations");
    this.jobs = Objects.requireNonNull(jobs, "jobs");
    this.events = Objects.requireNonNull(events, "events");
    this.jobWait = Objects.requireNonNull(jobWait, "jobWait");
  }

  @Scheduled(cron = "${keynest.keyring.rotation.cron:" + DEFAULT_CRON + "}")
  void tick() {
    run();
  }

  /** Runs one scheduled rotation now. */
  Result run() {
    if (!jobs.tryLock(jobWait)) {
      LOG.warn("Scheduled master key rotation skipped: a keyring migration or data key reseal batch kept running. Run "
        + "a manual rotation with keynest.keyring.rotate, or wait for the next scheduled run.");
      events.recordJob(SecurityEventLogger.Action.KEYRING_ROTATION_SCHEDULED, SecurityEventLogger.Outcome.ERROR);
      return Result.BUSY;
    }
    try {
      KeyringOperations.Scheduled scheduled = operations.rotateOnSchedule(holder.current());
      Result result = switch (scheduled.outcome()) {
        case ROTATED -> Result.ROTATED;
        case NO_CONFIRMED_BACKUP -> Result.NO_CONFIRMED_BACKUP;
        case KEYRING_FULL -> Result.KEYRING_FULL;
      };
      events.recordJob(SecurityEventLogger.Action.KEYRING_ROTATION_SCHEDULED,
        result == Result.ROTATED ? SecurityEventLogger.Outcome.SUCCESS : SecurityEventLogger.Outcome.REJECTED);
      return result;
    } catch (RuntimeException e) {
      // Never log the exception: it may name paths or rows. Nothing changed, and the current key stays active.
      // Later failures (stale code files, the re-wrap) are handled inside the rotation, so this one came before the swap.
      LOG.warn("Scheduled master key rotation failed before the new keyring was written; the current master key stays "
        + "active. Run a manual rotation with keynest.keyring.rotate, or wait for the next scheduled run.");
      events.recordJob(SecurityEventLogger.Action.KEYRING_ROTATION_SCHEDULED, SecurityEventLogger.Outcome.ERROR);
      return Result.FAILED;
    } finally {
      jobs.unlock();
    }
  }

  /**
   * Called on shutdown before the keyring is cleared: waits for a running rotation, migration or reseal batch, so that
   * the keyring it uses is not cleared under it. A job that keeps running past {@link #SHUTDOWN_WAIT} is left to the
   * shutdown; its keyring may then be cleared, and the next start finishes any re-wrap.
   */
  @Override
  public void close() {
    if (jobs.tryLock(SHUTDOWN_WAIT))
      jobs.unlock();
    else
      LOG.warn("Shutting down while a keyring job is still running; the next start finishes any re-wrap.");
  }
}
