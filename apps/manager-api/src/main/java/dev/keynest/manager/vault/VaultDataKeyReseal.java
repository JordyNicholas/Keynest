package dev.keynest.manager.vault;

import dev.keynest.manager.ai.SavedAiKeys;
import dev.keynest.manager.helper.HelperEndings;
import dev.keynest.manager.runtoken.RunTokens;
import dev.keynest.manager.auth.secondfactor.SecondFactorKeys;

import dev.keynest.manager.config.VaultKeyProperties;
import dev.keynest.manager.keyring.VaultKeys;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Moves items off retiring data keys (ADR-0026 §3). A data key becomes {@code retiring} when it reaches the encryption
 * threshold or when the operator rotates data keys by code; new writes already use the user's next key. This job, in
 * bounded batches, reseals each item whose envelope names a retiring key of its owner with the owner's active key, then
 * deletes each retiring key that no stored item names any more. A key is deleted only on the pass after the one that
 * first found it unused, so a read that loaded an item just before it moved can still open it.
 *
 * <p>
 * Progress lives in the rows: resealed items name the active key, and deleted keys leave the table, so a restart
 * resumes where it stopped. Each item is resealed in its own transaction under the owner lock, as user edits are.
 * Failures are counted, never logged with their exception (it may name envelope details), and retried on a later pass;
 * a key that a failing item still names stays until that item moves.
 */
@Component
public class VaultDataKeyReseal {
  private static final Logger LOG = LoggerFactory.getLogger(VaultDataKeyReseal.class);
  private final VaultItemRepository items;
  private final VaultSealMigrator migrator;
  private final VaultKeys keys;
  private final SecondFactorKeys secondFactors;
  private final SavedAiKeys savedAiKeys;
  private final RunTokens runTokens;
  private final HelperEndings helpers;
  private final int batchSize;
  private UUID cursor;
  /** Items that failed in this pass, skipped until the next pass so they cannot hold one user's batch forever. */
  private final Set<UUID> failedIds = new HashSet<>();
  private long resealedThisPass;
  private long failedThisPass;
  private long deletedThisPass;
  private long lastReportedFailures;
  /** Whether a pass moved, deleted or failed anything since the last "nothing left" line. */
  private boolean workSinceIdle;
  /** Retiring keys found unused per user on the last complete pass: deleted on this pass if still unused. */
  private Map<UUID, Set<String>> unusedLastPass = new HashMap<>();
  private Map<UUID, Set<String>> unusedThisPass = new HashMap<>();

  /**
   * What one batch did: items visited and resealed, failures, retiring keys deleted, and whether the users with
   * retiring keys were walked to the end.
   */
  public record Batch(int visited, int resealed, int failed, int deleted, boolean passComplete) {
  }

  public VaultDataKeyReseal(VaultItemRepository items, VaultSealMigrator migrator, VaultKeys keys,
    VaultKeyProperties properties, SecondFactorKeys secondFactors, SavedAiKeys savedAiKeys, RunTokens runTokens,
    HelperEndings helpers) {
    this.helpers = helpers;
    this.runTokens = runTokens;
    this.savedAiKeys = savedAiKeys;
    this.secondFactors = secondFactors;
    this.items = items;
    this.migrator = migrator;
    this.keys = keys;
    this.batchSize = properties.getSealMigration().getBatchSize();
  }

  /**
   * Runs one batch: at most {@code batch-size} items resealed. Synchronized so a slow batch and the next scheduled tick
   * never overlap in this instance.
   */
  public synchronized Batch runBatch() {
    if (!keys.keyringEnabled())
      return new Batch(0, 0, 0, 0, true);
    List<UUID> users = keys.usersWithRetiringDataKeys(cursor, batchSize);
    if (cursor == null && users.isEmpty() && workSinceIdle) {
      workSinceIdle = false;
      LOG.info("Data key reseal: no retiring data key is left; every item uses its owner's active data key.");
    }
    int visited = 0;
    int resealed = 0;
    int failed = 0;
    int deleted = 0;
    boolean usersDone = true;
    for (UUID user : users) {
      List<String> retiring = keys.retiringDataKeyIds(user);
      // ADR-0035 §5: an item whose password or sealed metadata names a retiring key moves.
      List<UUID> pending = items.findEnvelopesByUserId(user).stream()
        .filter(row -> VaultKeys.dataKeyIdOf(row.getEnvelopeBytes()).filter(retiring::contains).isPresent()
          || row.getMetadataEnvelope() != null
            && VaultKeys.dataKeyIdOf(row.getMetadataEnvelope()).filter(retiring::contains).isPresent())
        .map(VaultItemRepository.EnvelopeRow::getId).filter(id -> !failedIds.contains(id)).toList();
      if (visited + pending.size() > batchSize && visited > 0) {
        // This user's items do not fit in what is left of the batch: the next batch starts with them.
        usersDone = false;
        break;
      }
      int done = 0;
      for (UUID id : pending) {
        if (visited == batchSize)
          break;
        visited++;
        done++;
        try {
          if (migrator.resealDataKey(id) == VaultSealMigrator.Outcome.MIGRATED)
            resealed++;
        } catch (RuntimeException failure) {
          // Never log the exception: it may name envelope details. The item keeps its key for a later pass.
          failedIds.add(id);
          failed++;
        }
      }
      if (done < pending.size()) {
        // A user with more items than a batch: the next batch continues with the rest.
        usersDone = false;
        break;
      }
      try {
        // The owner's second-factor secret (ADR-0029) moves off a retiring key with the items.
        if (secondFactors.resealIfRetiring(user))
          resealed++;
      } catch (RuntimeException failure) {
        failed++;
      }
      try {
        // And the owner's saved AI provider keys (ADR-0041 §3).
        SavedAiKeys.Resealed saved = savedAiKeys.resealRetiring(user);
        resealed += saved.moved();
        failed += saved.failed();
      } catch (RuntimeException failure) {
        failed++;
      }
      try {
        // And what the owner's run tokens cover (ADR-0043 §3).
        RunTokens.Resealed tokens = runTokens.resealRetiring(user);
        resealed += tokens.moved();
        failed += tokens.failed();
      } catch (RuntimeException failure) {
        failed++;
      }
      try {
        // And the owner's agent run helpers and tasks (ADR-0047 §5).
        HelperEndings.Resealed rows = helpers.resealRetiring(user);
        resealed += rows.moved();
        failed += rows.failed();
      } catch (RuntimeException failure) {
        failed++;
      }
      try {
        VaultSealMigrator.RetiringKeys result = migrator.deleteUnusedRetiringDataKeys(user,
          unusedLastPass.getOrDefault(user, Set.of()));
        deleted += result.deleted();
        if (!result.unused().isEmpty())
          unusedThisPass.put(user, result.unused());
      } catch (RuntimeException failure) {
        failed++;
      }
      cursor = user;
    }
    resealedThisPass += resealed;
    failedThisPass += failed;
    deletedThisPass += deleted;
    if (resealed > 0 || deleted > 0 || failed > 0)
      workSinceIdle = true;
    boolean passComplete = usersDone && users.size() < batchSize;
    if (passComplete) {
      report();
      cursor = null;
      failedIds.clear();
      unusedLastPass = unusedThisPass;
      unusedThisPass = new HashMap<>();
      resealedThisPass = 0;
      failedThisPass = 0;
      deletedThisPass = 0;
    }
    return new Batch(visited, resealed, failed, deleted, passComplete);
  }

  private void report() {
    if (resealedThisPass == 0 && deletedThisPass == 0 && failedThisPass == lastReportedFailures)
      return;
    lastReportedFailures = failedThisPass;
    if (failedThisPass == 0)
      LOG.info("Data key reseal pass: {} items moved to their owners' active data keys, {} retiring data keys deleted.",
        resealedThisPass, deletedThisPass);
    else
      LOG.warn(
        "Data key reseal pass: {} items moved to their owners' active data keys, {} retiring data keys "
          + "deleted, {} items or keys could not be moved yet; a later pass retries them.",
        resealedThisPass, deletedThisPass, failedThisPass);
  }
}
