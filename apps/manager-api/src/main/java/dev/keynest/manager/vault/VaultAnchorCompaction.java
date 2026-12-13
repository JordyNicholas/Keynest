package dev.keynest.manager.vault;

import dev.keynest.manager.config.VaultKeyProperties;
import dev.keynest.manager.keyring.KeyringJobLock;
import dev.keynest.manager.security.SecurityEventLogger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

import java.time.Duration;
import java.util.Objects;
import java.util.Optional;

/**
 * ADR-0025 §2, compaction on a schedule: on {@code keynest.vault.anchor.compaction.cron} (default nightly at 03:30,
 * server time; {@code -} turns it off), every log with at least {@code keynest.vault.anchor.compaction.min-records}
 * records after its snapshot (default 1000) is replaced with one snapshot. Recording never waits for it.
 *
 * <ul>
 * <li>It holds {@link KeyringJobLock}, so it never runs with a master key rotation, a migration or a reseal batch
 * (ADR-0026 §3). It waits at most {@link #JOB_WAIT} for one to finish, then skips the run.</li>
 * <li>A run missed while the server was down is not caught up: logs only grow a little more until the next one.</li>
 * <li>Every run while the anchor is on records a {@code VAULT_ANCHOR_COMPACTION} security event with counts.</li>
 * </ul>
 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
final class VaultAnchorCompaction {

  private static final Logger LOG = LoggerFactory.getLogger(VaultAnchorCompaction.class);

  /** How long a run waits for a running keyring rotation, migration or reseal batch. */
  static final Duration JOB_WAIT = Duration.ofMinutes(5);

  private final VaultAnchor anchor;
  private final KeyringJobLock jobs;
  private final SecurityEventLogger events;
  private final long minRecords;
  private volatile Duration jobWait = JOB_WAIT;

  VaultAnchorCompaction(VaultAnchor anchor, KeyringJobLock jobs, SecurityEventLogger events,
    VaultKeyProperties properties) {
    this.anchor = Objects.requireNonNull(anchor, "anchor");
    this.jobs = Objects.requireNonNull(jobs, "jobs");
    this.events = Objects.requireNonNull(events, "events");
    this.minRecords = properties.getAnchor().getCompaction().getMinRecords();
  }

  @Scheduled(cron = "${keynest.vault.anchor.compaction.cron:" + VaultKeyProperties.Anchor.Compaction.DEFAULT_CRON + "}")
  void tick() {
    run();
  }

  /** Runs one compaction now; empty when the anchor is off. */
  Optional<VaultAnchor.Compaction> run() {
    if (!anchor.enabled())
      return Optional.empty();
    if (!jobs.tryLock(jobWait)) {
      LOG.warn(
        "Rollback anchor compaction skipped: a keyring rotation, migration or reseal batch kept running. The next "
          + "scheduled run compacts the logs.");
      events.recordAnchorCompaction(SecurityEventLogger.Outcome.REJECTED, 0, 0, 0, 0);
      return Optional.empty();
    }
    VaultAnchor.Compaction result;
    try {
      result = anchor.compact(minRecords);
    } finally {
      jobs.unlock();
    }
    if (result.compacted() > 0 || result.busy() > 0 || result.failed() > 0)
      LOG.info(
        "Rollback anchor compaction: {} logs compacted, {} below the threshold, {} left for the next run (a write "
          + "held the lock, or the run was interrupted), {} left as they were",
        result.compacted(), result.belowThreshold(), result.busy(), result.failed());
    events.recordAnchorCompaction(
      result.failed() > 0 ? SecurityEventLogger.Outcome.ERROR : SecurityEventLogger.Outcome.SUCCESS, result.compacted(),
      result.belowThreshold(), result.busy(), result.failed());
    return Optional.of(result);
  }

  /** Test seam: how long a run waits for another keyring job. */
  void jobWait(Duration wait) {
    this.jobWait = wait;
  }
}
