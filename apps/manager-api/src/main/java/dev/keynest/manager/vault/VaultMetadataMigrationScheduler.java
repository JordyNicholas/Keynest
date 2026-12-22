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
 * Runs the metadata job (ADR-0035 §6 and §7) on every installation, unlike the Seal migration, which the operator
 * starts: new and edited items are sealed from the first start, and this job moves the rest. With nothing pending a
 * batch is two small queries. {@code keynest.vault.metadata-migration.enabled=false} only for tests that place rows by
 * hand.
 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(name = "keynest.vault.metadata-migration.enabled", havingValue = "true", matchIfMissing = true)
class VaultMetadataMigrationScheduler {
  private static final Logger LOG = LoggerFactory.getLogger(VaultMetadataMigrationScheduler.class);
  private final VaultMetadataMigration migration;
  private final KeyringJobLock jobs;
  private final JobLeases leases;
  private final Duration interval;

  VaultMetadataMigrationScheduler(VaultMetadataMigration migration, KeyringJobLock jobs, JobLeases leases,
    @Value("${keynest.vault.metadata-migration.interval-millis:5000}") long intervalMillis) {
    this.migration = migration;
    this.jobs = jobs;
    this.leases = leases;
    this.interval = Duration.ofMillis(intervalMillis);
  }

  @Scheduled(initialDelayString = "${keynest.vault.metadata-migration.interval-millis:5000}", fixedDelayString = "${keynest.vault.metadata-migration.interval-millis:5000}")
  void tick() {
    // ADR-0026 §3: never while a scheduled master key rotation runs; the next tick goes on.
    if (!jobs.tryLock())
      return;
    try {
      // ADR-0027 §6: one instance at a time; each row is rewritten under its owner's row lock either way.
      leases.runExclusive("vault-metadata-migration", interval, migration::runBatch);
    } catch (RuntimeException failure) {
      LOG.warn("Vault metadata batch unavailable; a later batch will retry.");
    } finally {
      jobs.unlock();
    }
  }
}
