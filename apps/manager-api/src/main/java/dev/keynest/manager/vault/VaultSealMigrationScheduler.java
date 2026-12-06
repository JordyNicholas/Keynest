package dev.keynest.manager.vault;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/** Runs the Seal v2 migration only when the operator enabled it (ADR-0024 §5). */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(name = "keynest.vault.seal-migration.enabled", havingValue = "true")
class VaultSealMigrationScheduler {
  private static final Logger LOG = LoggerFactory.getLogger(VaultSealMigrationScheduler.class);
  private final VaultSealMigration migration;

  VaultSealMigrationScheduler(VaultSealMigration migration) {
    this.migration = migration;
  }

  @Scheduled(initialDelayString = "${keynest.vault.seal-migration.interval-millis:5000}", fixedDelayString = "${keynest.vault.seal-migration.interval-millis:5000}")
  void tick() {
    try {
      migration.runBatch();
    } catch (RuntimeException failure) {
      LOG.warn("Seal v2 migration batch unavailable; a later batch will retry.");
    }
  }
}
