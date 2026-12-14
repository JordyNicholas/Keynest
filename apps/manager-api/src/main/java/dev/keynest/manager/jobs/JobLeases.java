package dev.keynest.manager.jobs;

import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.convert.DurationStyle;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * ADR-0027 §6: installation-wide scheduled jobs run on one API instance at a time. A run claims its job's row in
 * {@code job_leases} with one conditional update, renews the lease while it works, and releases it at the end, so the
 * next run may land on any instance. A lease that is not renewed ends after twice the job's interval and never sooner
 * than five minutes, so a stopped instance blocks a job only that long. Times are database time.
 *
 * <p>A run that loses its lease (for example after a long pause) may overlap a run on another instance, so every job
 * that uses this must be safe to repeat.
 */
@Component
public final class JobLeases {
  static final Duration MIN_LEASE = Duration.ofMinutes(5);
  private static final int QUERY_TIMEOUT_SECONDS = 5;
  private static final Pattern NAME = Pattern.compile("[a-z][a-z0-9-]{0,63}");
  private static final Logger LOG = LoggerFactory.getLogger(JobLeases.class);

  private final JdbcTemplate jdbc;
  private final UUID holder;
  private final Duration minLease;
  private final ScheduledExecutorService renewer;

  @Autowired
  public JobLeases(JdbcTemplate jdbc) {
    this(jdbc, UUID.randomUUID(), MIN_LEASE);
  }

  JobLeases(JdbcTemplate jdbc, UUID holder, Duration minLease) {
    // Its own template with a query timeout: one hung statement must not hold every job's renewal.
    this.jdbc = new JdbcTemplate(Objects.requireNonNull(jdbc.getDataSource(), "data source"));
    this.jdbc.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
    this.holder = Objects.requireNonNull(holder);
    if (minLease.compareTo(Duration.ofSeconds(1)) < 0)
      throw new IllegalArgumentException("minimum lease must be at least one second");
    this.minLease = minLease;
    this.renewer = Executors.newSingleThreadScheduledExecutor(task -> {
      Thread thread = new Thread(task, "keynest-job-lease-renewer");
      thread.setDaemon(true);
      return thread;
    });
  }

  /**
   * Runs {@code task} only if this instance holds {@code job}'s lease, and releases the lease afterwards.
   *
   * @param job      a lower-case job name, letters, digits and hyphens
   * @param interval the job's own interval; the lease is twice that, and never shorter than the minimum
   * @return {@code true} when the task ran, {@code false} when another instance held the lease or the database could
   *         not be reached
   */
  public boolean runExclusive(String job, Duration interval, Runnable task) {
    if (job == null || !NAME.matcher(job).matches())
      throw new IllegalArgumentException("invalid job name");
    Objects.requireNonNull(task);
    long leaseSeconds = leaseSeconds(interval);
    // Lease statements must commit on their own: inside a caller's transaction PostgreSQL would freeze
    // CURRENT_TIMESTAMP, a refused INSERT would abort that transaction, and other instances would not see the lease.
    if (TransactionSynchronizationManager.isActualTransactionActive())
      throw new IllegalStateException("job leases must not run inside a transaction");
    try {
      if (!claim(job, leaseSeconds))
        return false;
    } catch (DataAccessException unavailable) {
      // Never log the exception: it may carry statements or connection details.
      LOG.warn("Job lease unavailable for {}; the next run will retry.", job);
      return false;
    }
    Run run = new Run(job, leaseSeconds);
    ScheduledFuture<?> renewal = null;
    try {
      long every = Math.max(1, leaseSeconds / 3);
      renewal = renewer.scheduleWithFixedDelay(run::renew, every, every, TimeUnit.SECONDS);
      task.run();
      return true;
    } finally {
      run.finish();
      if (renewal != null)
        renewal.cancel(false);
      release(job);
    }
  }

  /** One run's renewals. Once the run finishes, no renewal can reach the database, so a release stays released. */
  private final class Run {
    private final String job;
    private final long leaseSeconds;
    private boolean finished;
    private boolean lossReported;

    Run(String job, long leaseSeconds) {
      this.job = job;
      this.leaseSeconds = leaseSeconds;
    }

    synchronized void renew() {
      if (finished)
        return;
      try {
        int updated = jdbc.update("""
          UPDATE job_leases SET lease_until = CURRENT_TIMESTAMP + (CAST(? AS BIGINT) * INTERVAL '1' SECOND)
          WHERE job_name = ? AND holder = ? AND lease_until > CURRENT_TIMESTAMP
          """, leaseSeconds, job, holder);
        if (updated == 0 && !lossReported) {
          lossReported = true;
          LOG.warn("Job lease for {} ended during a run; another instance may run the job at the same time.", job);
        }
      } catch (DataAccessException unavailable) {
        LOG.warn("Job lease renewal failed for {}; the lease ends on its own if this keeps failing.", job);
      }
    }

    synchronized void finish() {
      finished = true;
    }
  }

  /**
   * Reads a job interval as {@code @Scheduled} accepts it: whole milliseconds or ISO-8601 ({@code PT30S}). Plain
   * strings keep schedulers free of a conversion service.
   */
  public static Duration interval(String value) {
    if (value == null || value.isBlank())
      throw new IllegalArgumentException("job interval is required");
    return DurationStyle.detectAndParse(value.trim());
  }

  long leaseSeconds(Duration interval) {
    if (interval == null || interval.isNegative() || interval.isZero())
      throw new IllegalArgumentException("job interval must be positive");
    Duration twice = interval.multipliedBy(2);
    Duration lease = twice.compareTo(minLease) < 0 ? minLease : twice;
    return Math.max(1, (lease.toMillis() + 999) / 1000);
  }

  boolean claim(String job, long leaseSeconds) {
    int updated = jdbc.update("""
      UPDATE job_leases SET holder = ?, lease_until = CURRENT_TIMESTAMP + (CAST(? AS BIGINT) * INTERVAL '1' SECOND)
      WHERE job_name = ? AND (lease_until <= CURRENT_TIMESTAMP OR holder = ?)
      """, holder, leaseSeconds, job, holder);
    if (updated == 1)
      return true;
    try {
      return jdbc.update("""
        INSERT INTO job_leases (job_name, holder, lease_until)
        VALUES (?, ?, CURRENT_TIMESTAMP + (CAST(? AS BIGINT) * INTERVAL '1' SECOND))
        """, job, holder, leaseSeconds) == 1;
    } catch (DuplicateKeyException held) {
      return false;
    }
  }

  private void release(String job) {
    try {
      jdbc.update("UPDATE job_leases SET lease_until = CURRENT_TIMESTAMP WHERE job_name = ? AND holder = ?", job,
        holder);
    } catch (DataAccessException unavailable) {
      LOG.warn("Job lease release failed for {}; the lease ends on its own.", job);
    }
  }

  @PreDestroy
  void stop() {
    renewer.shutdownNow();
  }
}
