package dev.keynest.manager.vault;

import dev.keynest.manager.config.VaultKeyProperties;
import dev.keynest.manager.keyring.VaultFloors;
import dev.keynest.manager.keyring.VaultKeys;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Limit;
import org.springframework.stereotype.Component;

/**
 * Bounded batches of the metadata job (ADR-0035 §6 and §7). In the sealed mode it seals the metadata of each item that
 * is already on Seal v2 and its target key, and rewrites the password as item AAD v3 under the next generation; once no
 * row has plain metadata, Manager raises the metadata floor. In the plain-again mode it writes each item's metadata
 * back into the plain columns, with item AAD v2, and logs once that the previous release may start. Progress lives in
 * the rows; the in-memory cursor only moves one pass past rows that fail, and a later pass retries them.
 */
@Component
public class VaultMetadataMigration {
  private static final Logger LOG = LoggerFactory.getLogger(VaultMetadataMigration.class);
  private final VaultItemRepository items;
  private final VaultSealMigrator migrator;
  private final VaultMetadataSeal metadata;
  private final VaultKeys keys;
  private final VaultFloors floors;
  private final int batchSize;
  private UUID cursor;
  private long migratedThisPass;
  private long failedThisPass;
  /** What the last complete pass reported, so an idle job logs nothing new. */
  private String lastReport = "";

  /** What one batch did; {@code passComplete} means the pending set was walked to its end. */
  public record Batch(int visited, int migrated, int failed, boolean passComplete, long remaining) {
  }

  public VaultMetadataMigration(VaultItemRepository items, VaultSealMigrator migrator, VaultMetadataSeal metadata,
    VaultKeys keys, VaultFloors floors, VaultKeyProperties properties) {
    this.items = items;
    this.migrator = migrator;
    this.metadata = metadata;
    this.keys = keys;
    this.floors = floors;
    this.batchSize = properties.getSealMigration().getBatchSize();
  }

  /** Runs one batch. Synchronized so a slow batch and the next scheduled tick never overlap in this instance. */
  public synchronized Batch runBatch() {
    boolean sealing = metadata.sealsMetadata();
    boolean dataKeys = keys.dataKeyWrites();
    List<UUID> ids;
    if (sealing)
      ids = cursor == null
        ? items.findMetadataSealCandidates(dataKeys, Limit.of(batchSize))
        : items.findMetadataSealCandidatesAfter(dataKeys, cursor, Limit.of(batchSize));
    else
      ids = cursor == null
        ? items.findMetadataPlainCandidates(Limit.of(batchSize))
        : items.findMetadataPlainCandidatesAfter(cursor, Limit.of(batchSize));
    int migrated = 0;
    int failed = 0;
    for (UUID id : ids) {
      try {
        if (migrator.migrateMetadata(id) == VaultSealMigrator.Outcome.MIGRATED)
          migrated++;
      } catch (RuntimeException failure) {
        // Never log the exception: it may name envelope details. The row stays pending for a later pass.
        failed++;
      }
      cursor = id;
    }
    migratedThisPass += migrated;
    failedThisPass += failed;
    boolean passComplete = ids.size() < batchSize;
    long remaining = -1;
    if (passComplete) {
      remaining = sealing ? items.countMetadataNotSealed() : items.countMetadataSealed();
      report(sealing, remaining);
      cursor = null;
      migratedThisPass = 0;
      failedThisPass = 0;
      if (sealing && remaining == 0)
        try {
          // §6: with nothing left, Manager raises the metadata floor itself (keyring on only).
          floors.raiseMetadataIfReady();
        } catch (RuntimeException failure) {
          LOG.warn("Every item's metadata is sealed, but the metadata floor could not be raised and recorded: {}",
            failure.getClass().getSimpleName());
        }
    }
    return new Batch(ids.size(), migrated, failed, passComplete, remaining);
  }

  private void report(boolean sealing, long remaining) {
    // A pass like the last one (an idle job, or rows that wait for the keyring migration) is not logged again.
    String report = sealing + ":" + migratedThisPass + ":" + failedThisPass + ":" + remaining;
    if (report.equals(lastReport))
      return;
    lastReport = report;
    if (sealing && remaining == 0 && migratedThisPass == 0)
      return;
    if (!sealing && remaining == 0)
      LOG.info("Metadata written back plain: {} items in the last pass, none sealed. Every item's label, URL, username "
        + "and policy ID are in the plain columns, the metadata floor is removed, and the previous release may start "
        + "now (docs/operators/metadata-sealing.md).", migratedThisPass);
    else if (!sealing)
      LOG.warn(
        "Writing metadata back plain: {} items in the last pass, {} could not be written, {} still sealed. Do not "
          + "start the previous release yet.",
        migratedThisPass, failedThisPass, remaining);
    else if (remaining == 0)
      LOG.info("Metadata sealing complete: {} items sealed in the last pass, none left with plain metadata.",
        migratedThisPass);
    else
      LOG.info(
        "Metadata sealing pass: {} items sealed, {} could not be sealed yet, {} still have plain metadata (items "
          + "the Seal or keyring migration has not moved yet wait for it).",
        migratedThisPass, failedThisPass, remaining);
  }
}
