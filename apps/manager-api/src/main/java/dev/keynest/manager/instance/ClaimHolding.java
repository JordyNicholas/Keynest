package dev.keynest.manager.instance;

import java.time.Duration;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * One installation claim held by one process on one database (ADR-0027 §8). It is taken at startup, renewed on its own
 * thread, checked by every vault write and keyring job, and released at a clean stop. Once lost it stays lost: vault
 * writes and keyring jobs are refused and {@code onLoss} runs, which in production exits the process.
 */
final class ClaimHolding {
  private static final Logger LOG = LoggerFactory.getLogger(ClaimHolding.class);
  private static final int QUERY_TIMEOUT_SECONDS = 5;
  private static final int TAKEOVER_TIMEOUT_SECONDS = 30;

  /** How long a claim lasts without renewal, how often it is renewed, and when a renewal counts as late. */
  record Timing(Duration valid, Duration renewEvery, Duration late, Duration startupWait, Duration retryEvery) {
    static final Timing PRODUCTION = new Timing(Duration.ofSeconds(60), Duration.ofSeconds(15), Duration.ofSeconds(30),
      Duration.ofSeconds(65), Duration.ofSeconds(2));
  }

  private final UUID holder;
  private final Timing timing;
  private final LongSupplier nanos;
  private final Runnable onLoss;
  private final boolean postgres;
  private final long generation;
  private final ScheduledExecutorService renewer;
  private volatile JdbcTemplate jdbc;
  private volatile long lastRenewed;
  private volatile boolean lost;

  private ClaimHolding(JdbcTemplate jdbc, UUID holder, Timing timing, LongSupplier nanos, Runnable onLoss,
    boolean postgres, long generation) {
    this.jdbc = jdbc;
    this.holder = holder;
    this.timing = timing;
    this.nanos = nanos;
    this.onLoss = onLoss;
    this.postgres = postgres;
    this.generation = generation;
    this.lastRenewed = nanos.getAsLong();
    this.renewer = Executors.newSingleThreadScheduledExecutor(task -> {
      Thread thread = new Thread(task, "keynest-installation-claim");
      thread.setDaemon(true);
      return thread;
    });
  }

  /**
   * Takes the claim, waiting up to {@code timing.startupWait()} for a claim another instance holds to end. Refuses
   * startup when it does not end.
   */
  static ClaimHolding take(JdbcTemplate source, UUID holder, Timing timing, LongSupplier nanos, Runnable onLoss) {
    Objects.requireNonNull(source.getDataSource(), "data source");
    JdbcTemplate jdbc = autocommit(source);
    boolean postgres = isPostgres(jdbc);
    JdbcTemplate takeover = new JdbcTemplate(source.getDataSource());
    takeover.setQueryTimeout(TAKEOVER_TIMEOUT_SECONDS);
    TransactionTemplate transaction = new TransactionTemplate(new DataSourceTransactionManager(source.getDataSource()));
    long deadline = nanos.getAsLong() + timing.startupWait().toNanos();
    while (true) {
      Long taken;
      try {
        taken = transaction.execute(status -> tryTake(takeover, holder, timing));
      } catch (DataAccessException busy) {
        // A takeover waits for writes that still hold the old generation; a timeout here retries.
        taken = null;
      }
      if (taken != null) {
        ClaimHolding holding = new ClaimHolding(jdbc, holder, timing, nanos, onLoss, postgres, taken);
        holding.start();
        LOG.info("Installation claim taken (generation {}): this is the only API instance with the keyring on "
          + "(ADR-0027 §8).", taken);
        return holding;
      }
      if (nanos.getAsLong() - deadline >= 0)
        throw new IllegalStateException("keyring refused: another API instance with the keyring on holds the "
          + "installation claim (ADR-0027 §8). Run one instance while the keyring is on; a stopped instance "
          + "releases the claim at once, and a crashed one within " + timing.valid().toSeconds() + " seconds.");
      sleep(timing.retryEvery());
    }
  }

  private static Long tryTake(JdbcTemplate jdbc, UUID holder, Timing timing) {
    int claimed = jdbc.update("""
      UPDATE installation_claim
      SET holder = ?, claim_until = CURRENT_TIMESTAMP + (CAST(? AS BIGINT) * INTERVAL '1' SECOND)
      WHERE id = 1 AND claim_until <= CURRENT_TIMESTAMP
      """, holder, timing.valid().toSeconds());
    if (claimed != 1)
      return null;
    // Waits on PostgreSQL until every write that checked the old generation has committed or rolled back.
    jdbc.update("UPDATE installation_fence SET generation = generation + 1 WHERE id = 1");
    Long generation = jdbc.queryForObject("SELECT generation FROM installation_fence WHERE id = 1", Long.class);
    jdbc.update("UPDATE installation_claim SET generation = ? WHERE id = 1", generation);
    return generation;
  }

  private void start() {
    long every = timing.renewEvery().toMillis();
    renewer.scheduleWithFixedDelay(this::renew, every, every, TimeUnit.MILLISECONDS);
  }

  long generation() {
    return generation;
  }

  /** Lets renewals and releases use another live connection pool of this process. */
  void use(JdbcTemplate source) {
    this.jdbc = autocommit(source);
  }

  void renew() {
    if (lost)
      return;
    if (late()) {
      lose("the last renewal is more than " + timing.late().toSeconds() + " seconds old");
      return;
    }
    try {
      int renewed = jdbc.update("""
        UPDATE installation_claim SET claim_until = CURRENT_TIMESTAMP + (CAST(? AS BIGINT) * INTERVAL '1' SECOND)
        WHERE id = 1 AND holder = ? AND generation = ? AND claim_until > CURRENT_TIMESTAMP
        """, timing.valid().toSeconds(), holder, generation);
      if (renewed == 1)
        lastRenewed = nanos.getAsLong();
      else
        lose("the claim ended or another instance took it");
    } catch (DataAccessException unavailable) {
      // Never log the exception: it may carry statements or connection details.
      lose("the database could not renew it");
    }
  }

  /**
   * Checked by a vault write before its commit, on the write's own connection. On PostgreSQL the fence row is
   * share-locked until the commit, so a takeover waits for this write and the write never commits after it.
   */
  void verifyInTransaction(JdbcTemplate transactional) {
    requireCurrent();
    Long current;
    try {
      current = transactional.queryForObject(
        "SELECT generation FROM installation_fence WHERE id = 1" + (postgres ? " FOR SHARE" : ""), Long.class);
    } catch (DataAccessException unavailable) {
      throw new InstallationClaimLost();
    }
    if (current == null || current != generation) {
      lose("another instance took the claim");
      throw new InstallationClaimLost();
    }
  }

  /** Checked by a keyring job before it starts. */
  boolean holdsForJob() {
    try {
      requireCurrent();
      Long current = jdbc.queryForObject("SELECT generation FROM installation_fence WHERE id = 1", Long.class);
      if (current != null && current == generation)
        return true;
      lose("another instance took the claim");
      return false;
    } catch (InstallationClaimLost refused) {
      return false;
    } catch (DataAccessException unavailable) {
      LOG.warn("Keyring job skipped: the installation claim could not be checked.");
      return false;
    }
  }

  private void requireCurrent() {
    if (lost)
      throw new InstallationClaimLost();
    if (late()) {
      lose("the last renewal is more than " + timing.late().toSeconds() + " seconds old");
      throw new InstallationClaimLost();
    }
  }

  boolean lost() {
    return lost;
  }

  private boolean late() {
    return nanos.getAsLong() - lastRenewed > timing.late().toNanos();
  }

  private void lose(String reason) {
    synchronized (this) {
      if (lost)
        return;
      lost = true;
    }
    LOG.error("Installation claim lost: {}. Vault writes and keyring jobs stop, and this instance exits (ADR-0027 §8).",
      reason);
    renewer.shutdownNow();
    onLoss.run();
  }

  /** A clean stop: ends the claim at once, so the next instance need not wait. */
  void release() {
    renewer.shutdownNow();
    if (lost)
      return;
    try {
      jdbc.update("UPDATE installation_claim SET claim_until = CURRENT_TIMESTAMP "
        + "WHERE id = 1 AND holder = ? AND generation = ?", holder, generation);
    } catch (DataAccessException unavailable) {
      LOG.warn("Installation claim release failed; it ends on its own within {} seconds.", timing.valid().toSeconds());
    }
  }

  private static JdbcTemplate autocommit(JdbcTemplate source) {
    JdbcTemplate jdbc = new JdbcTemplate(Objects.requireNonNull(source.getDataSource(), "data source"));
    jdbc.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
    return jdbc;
  }

  private static boolean isPostgres(JdbcTemplate jdbc) {
    String product = jdbc.execute((ConnectionCallback<String>) c -> c.getMetaData().getDatabaseProductName());
    return product != null && product.toLowerCase(java.util.Locale.ROOT).contains("postgres");
  }

  private static void sleep(Duration wait) {
    try {
      Thread.sleep(wait.toMillis());
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("keyring refused: interrupted while waiting for the installation claim");
    }
  }
}
