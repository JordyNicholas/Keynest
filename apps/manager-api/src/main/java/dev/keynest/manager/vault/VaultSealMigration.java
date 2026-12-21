package dev.keynest.manager.vault;

import dev.keynest.manager.auth.secondfactor.SecondFactorKeys;

import dev.keynest.manager.config.VaultKeyProperties;
import dev.keynest.manager.keyring.VaultFloors;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Limit;
import org.springframework.stereotype.Component;

/**
 * Bounded batches of the Seal v2 migration (ADR-0024 §5), which with data key writes also moves rows to per-user
 * data keys (ADR-0026 §4). Progress lives in the rows themselves (migrated rows leave
 * the pending set), so it survives restarts and needs no cursor in the database. The in-memory cursor only keeps one
 * pass moving past rows that fail; a later pass retries them.
 */
@Component
public class VaultSealMigration {
  private static final Logger LOG = LoggerFactory.getLogger(VaultSealMigration.class);
  private final VaultItemRepository items;
  private final VaultSealMigrator migrator;
  private final VaultService vault;
  private final SecondFactorKeys secondFactors;
  private final VaultFloors floors;
  private final int batchSize;
  private UUID cursor;
  private long migratedThisPass;
  private long failedThisPass;
  private long lastReportedFailures = -1;

  /** What one batch did; {@code passComplete} means the pending set was walked to its end. */
  public record Batch(int visited, int migrated, int failed, boolean passComplete, long remaining) {
  }

  public VaultSealMigration(VaultItemRepository items, VaultSealMigrator migrator, VaultService vault,
    VaultKeyProperties properties, SecondFactorKeys secondFactors, VaultFloors floors) {
    this.secondFactors = secondFactors;
    this.floors = floors;
    this.items = items;
    this.migrator = migrator;
    this.vault = vault;
    this.batchSize = properties.getSealMigration().getBatchSize();
  }

  /** Runs one batch. Synchronized so a slow batch and the next scheduled tick never overlap in this instance. */
  public synchronized Batch runBatch() {
    boolean dataKeys = vault.migratesToDataKeys();
    List<UUID> ids;
    if (dataKeys)
      ids = cursor == null
        ? items.findDataKeyMigrationCandidates(Limit.of(batchSize))
        : items.findDataKeyMigrationCandidatesAfter(cursor, Limit.of(batchSize));
    else
      ids = cursor == null
        ? items.findSealMigrationCandidates(Limit.of(batchSize))
        : items.findSealMigrationCandidatesAfter(cursor, Limit.of(batchSize));
    int migrated = 0;
    int failed = 0;
    for (UUID id : ids) {
      try {
        if (migrator.migrate(id) == VaultSealMigrator.Outcome.MIGRATED)
          migrated++;
      } catch (RuntimeException failure) {
        // Never log the exception: it may name envelope details. The row stays pending for a later pass.
        failed++;
      }
      cursor = id;
    }
    boolean passComplete = ids.size() < batchSize;
    if (passComplete && dataKeys) {
      // Second-factor secrets (ADR-0029) move to data keys once the items' pass has reached its end.
      var secrets = secondFactors.migrateToDataKeys(batchSize);
      migrated += secrets.moved();
      failed += secrets.failed();
    }
    migratedThisPass += migrated;
    failedThisPass += failed;
    long remaining = -1;
    if (passComplete) {
      remaining = dataKeys
        ? items.countDataKeyMigrationPending() + secondFactors.pendingDataKeyMigration()
        : items.countSealMigrationPending();
      report(remaining, dataKeys);
      cursor = null;
      migratedThisPass = 0;
      failedThisPass = 0;
      // ADR-0033 §5 (T05): with nothing left, Manager raises the floors itself (keyring on only). A failure to record
      // them leaves the floors as they were; the next pass or start tries again.
      if (remaining == 0)
        try {
          floors.raiseIfReady();
        } catch (RuntimeException failure) {
          LOG.warn("The migration left nothing pending, but the floors could not be raised and recorded: {}",
            failure.getClass().getSimpleName());
        }
    }
    return new Batch(ids.size(), migrated, failed, passComplete, remaining);
  }

  private void report(long remaining, boolean dataKeys) {
    if (migratedThisPass == 0 && failedThisPass == lastReportedFailures)
      return;
    lastReportedFailures = failedThisPass;
    if (remaining == 0 && dataKeys) {
      LOG.info("Keyring migration complete: {} rows migrated in the last pass, none pending. Manager raises the Seal, "
        + "item AAD and legacy floors itself unless keynest.vault.automatic-floors=false; then the operator may raise "
        + "keynest.vault.seal-floor=v2, then keynest.vault.aad-floor=v2, then keynest.keyring.legacy-floor=refuse.",
        migratedThisPass);
    } else if (remaining == 0) {
      LOG.info(
        "Seal v2 migration complete: {} rows migrated in the last pass, none pending. "
          + "The operator may now raise keynest.vault.seal-floor=v2, then keynest.vault.aad-floor=v2.",
        migratedThisPass);
    } else {
      LOG.warn("{} pass: {} rows migrated, {} rows could not be migrated, {} rows pending.",
        dataKeys ? "Keyring migration" : "Seal v2 migration", migratedThisPass, failedThisPass, remaining);
    }
  }
}
