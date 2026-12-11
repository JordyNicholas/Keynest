package dev.keynest.manager.vault;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Runs the Seal v2 migration only when the operator enabled it (ADR-0024 §5), or the keyring migration to per-user
 * data keys (ADR-0026 §4), which is the same pass with a data key target.
 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnExpression("${keynest.vault.seal-migration.enabled:false} or ${keynest.keyring.migration.enabled:false}")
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
      LOG.warn("Vault migration batch unavailable; a later batch will retry.");
    }
  }
}
