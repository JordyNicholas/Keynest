package dev.keynest.manager.vault;

import dev.keynest.manager.jobs.JobLeases;
import dev.keynest.manager.keyring.KeyringJobLock;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Runs the Recently deleted purge (ADR-0036 §4) on every installation, one instance at a time, never while a scheduled
 * master key rotation runs. {@code keynest.vault.recently-deleted.purge-enabled=false} only for tests that place rows by
 * hand.
 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(name = "keynest.vault.recently-deleted.purge-enabled", havingValue = "true", matchIfMissing = true)
class VaultRecentlyDeletedPurgeScheduler {
  private static final Logger LOG = LoggerFactory.getLogger(VaultRecentlyDeletedPurgeScheduler.class);
  private final VaultRecentlyDeletedPurge purge;
  private final KeyringJobLock jobs;
  private final JobLeases leases;
  private final Duration interval;

  VaultRecentlyDeletedPurgeScheduler(VaultRecentlyDeletedPurge purge, KeyringJobLock jobs, JobLeases leases,
    @Value("${keynest.vault.recently-deleted.purge-interval-millis:3600000}") long intervalMillis) {
    this.purge = purge;
    this.jobs = jobs;
    this.leases = leases;
    this.interval = Duration.ofMillis(intervalMillis);
  }

  @Scheduled(initialDelayString = "${keynest.vault.recently-deleted.purge-interval-millis:3600000}", fixedDelayString = "${keynest.vault.recently-deleted.purge-interval-millis:3600000}")
  void tick() {
    if (!jobs.tryLock())
      return;
    try {
      leases.runExclusive("vault-recently-deleted-purge", interval, purge::run);
    } catch (RuntimeException failure) {
      LOG.warn("Recently deleted purge unavailable; a later run will retry.");
    } finally {
      jobs.unlock();
    }
  }
}
