package dev.keynest.manager.vault;

import dev.keynest.manager.auth.UserAccountRepository;
import dev.keynest.manager.config.VaultKeyProperties;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Limit;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * ADR-0036 §4: deletes for good the items whose time in Recently deleted has passed. Each owner's items go in bounded
 * batches, one transaction each, under the owner lock that user edits take; the deletes go through the entity, so the
 * rollback anchor records them, and links to a purged login are cleared first. It logs counts only.
 */
@Component
class VaultRecentlyDeletedPurge {
  static final int OWNERS_PER_RUN = 100;
  static final int ITEMS_PER_BATCH = 100;
  private static final Logger LOG = LoggerFactory.getLogger(VaultRecentlyDeletedPurge.class);

  private final VaultItemRepository items;
  private final UserAccountRepository users;
  private final VaultBatchDeleteService batch;
  private final TransactionTemplate transaction;
  private final Duration retention;
  private final Clock clock;

  @Autowired
  VaultRecentlyDeletedPurge(VaultItemRepository items, UserAccountRepository users, VaultBatchDeleteService batch,
    PlatformTransactionManager transactions, VaultKeyProperties properties) {
    this(items, users, batch, transactions, properties, Clock.systemUTC());
  }

  VaultRecentlyDeletedPurge(VaultItemRepository items, UserAccountRepository users, VaultBatchDeleteService batch,
    PlatformTransactionManager transactions, VaultKeyProperties properties, Clock clock) {
    this.items = items;
    this.users = users;
    this.batch = batch;
    this.transaction = new TransactionTemplate(transactions);
    this.transaction.setTimeout(30);
    this.retention = Duration.ofDays(properties.getRecentlyDeleted().getDays());
    this.clock = clock;
  }

  /** One run: returns how many items were deleted for good. */
  int run() {
    return run(clock);
  }

  /**
   * One run as of {@code at}'s current time. Every owner with items past the retention is visited, in ID order, so an
   * owner whose items can't be purged doesn't hold up the others; an item that fails is retried alone, so it doesn't
   * hold up the rest of its owner's items either.
   */
  int run(Clock at) {
    Instant cutoff = at.instant().minus(retention);
    int purged = 0;
    int failed = 0;
    UUID after = null;
    List<UUID> owners;
    do {
      owners = after == null
        ? items.findOwnersWithDeletedBefore(cutoff, Limit.of(OWNERS_PER_RUN))
        : items.findOwnersWithDeletedBeforeAfter(cutoff, after, Limit.of(OWNERS_PER_RUN));
      for (UUID owner : owners) {
        after = owner;
        Outcome outcome = purgeOwner(owner, cutoff);
        purged += outcome.purged();
        failed += outcome.failed();
      }
    } while (owners.size() == OWNERS_PER_RUN);
    if (purged > 0 || failed > 0)
      LOG.info("Recently deleted purge: {} items deleted for good, {} could not be deleted yet.", purged, failed);
    return purged;
  }

  private Outcome purgeOwner(UUID owner, Instant cutoff) {
    int purged = 0;
    try {
      int count;
      do {
        count = batch(owner, cutoff, null);
        purged += count;
      } while (count == ITEMS_PER_BATCH);
      return new Outcome(purged, 0);
    } catch (RuntimeException batchFailed) {
      // One item the anchor or the database refuses: the rest of the owner's items go one at a time.
      int failed = 0;
      List<UUID> due = items.findDeletedIdsBefore(owner, cutoff, Limit.of(ITEMS_PER_BATCH * 10));
      for (UUID id : due) {
        try {
          purged += batch(owner, cutoff, id);
        } catch (RuntimeException itemFailed) {
          // The item stays and the next run tries again; no item detail is logged.
          failed++;
        }
      }
      return new Outcome(purged, failed);
    }
  }

  /** Purges one bounded batch of the owner's items, or only {@code only} when given; returns how many went. */
  private int batch(UUID owner, Instant cutoff, UUID only) {
    Integer done = transaction.execute(status -> {
      if (users.findForPolicyUpdate(owner).isEmpty())
        return 0;
      List<VaultItem> due = only == null
        ? items.findDeletedBefore(owner, cutoff, Limit.of(ITEMS_PER_BATCH))
        : items.findByIdAndUserId(only, owner).filter(item -> item.isDeleted() && item.getDeletedAt().isBefore(cutoff))
          .stream().toList();
      batch.purge(owner, due);
      return due.size();
    });
    return done == null ? 0 : done;
  }

  private record Outcome(int purged, int failed) {
  }
}
