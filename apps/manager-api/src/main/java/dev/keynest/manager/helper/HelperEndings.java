package dev.keynest.manager.helper;

import dev.keynest.manager.helper.HelperRows.Ask;
import dev.keynest.manager.helper.HelperRows.Helper;
import dev.keynest.manager.helper.HelperRows.Run;
import dev.keynest.manager.helper.HelperRows.Session;
import dev.keynest.manager.helper.HelperRows.Task;
import dev.keynest.manager.keyring.VaultKeys;
import java.time.Clock;
import java.time.Duration;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * What ends agent runs' setup all at once (ADR-0047 §7), what the clean-up job removes, and moving its rows between data
 * keys (ADR-0026 §3).
 */
@Service
public class HelperEndings {
  static final int BATCH = 500;
  private static final Logger LOG = LoggerFactory.getLogger(HelperEndings.class);

  /** What a pass over one owner's rows on retiring data keys did. */
  public record Resealed(int moved, int deleted, int failed) {
  }

  private enum Moved {
    MOVED, DELETED, NOTHING
  }

  private final HelperStore store;
  private final HelperSeals seals;
  private final Helpers helpers;
  private final Runs runs;
  private final Clock clock;
  private final TransactionTemplate transaction;

  HelperEndings(HelperStore store, HelperSeals seals, Helpers helpers, Runs runs, Clock clock,
    PlatformTransactionManager transactions) {
    this.store = store;
    this.seals = seals;
    this.helpers = helpers;
    this.runs = runs;
    this.clock = clock;
    transaction = new TransactionTemplate(transactions);
    transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    transaction.setTimeout(10);
  }

  /**
   * Ends every helper session and start code of the owner, with their open runs, and every permission to ask, in the
   * caller's transaction that changes how the owner signs in and holds the owner lock. Allowed tasks stay: without the others they do nothing.
   */
  @Transactional(propagation = Propagation.MANDATORY)
  public void endAll(UUID owner) {
    store.sessions(owner).forEach(helpers::ended);
    store.deleteAsks(owner);
  }

  /** With the switch off, all of it ends at the start, and only the helpers' names and the receipts stay. Returns how many rows went. */
  int endEverything() {
    return runs.endEverything() + store.deleteAllAuthority();
  }

  /**
   * Ends sessions, codes, permissions and runs whose time is over, and removes rows that were sealed before the keyring
   * was on, which nothing opens, and runs that ended longer ago than {@code receipts}.
   */
  void removeOver(Duration receipts) {
    runs.settleAll();
    store.deleteRunsEndedBefore(clock.instant().minus(receipts));
    var now = clock.instant();
    for (Session over : store.expiredSessions(now, BATCH))
      underLock(over.owner(), () -> store.session(over.owner(), over.helper())
        .filter(row -> !row.expiresAt().isAfter(now)).ifPresent(helpers::ended));
    store.deleteOverAsks(now);
    for (Helper row : store.everyHelper())
      if (seals.foreign(row.owner(), row.sealed()))
        underLock(row.owner(), () -> store.deleteHelper(row.owner(), row.id()));
    for (Session row : store.everySession())
      if (seals.foreign(row.owner(), row.sealed()))
        underLock(row.owner(), () -> store.delete(row));
    for (Task row : store.everyTask())
      if (seals.foreign(row.owner(), row.sealed()))
        underLock(row.owner(), () -> store.delete(row));
    for (Ask row : store.everyAsk())
      if (seals.foreign(row.owner(), row.sealed()))
        underLock(row.owner(), () -> store.deleteAsk(row.owner(), row.connection()));
  }

  private void underLock(UUID owner, Runnable change) {
    transaction.executeWithoutResult(status -> {
      if (store.lockOwner(owner))
        change.run();
    });
  }

  // ---- the keyring ---------------------------------------------------------------------------------------------------

  /** The data keys the owner's rows name; the caller holds the owner lock. */
  public Set<String> dataKeyIdsOf(UUID owner) {
    Set<String> named = new HashSet<>();
    store.helpers(owner).forEach(row -> VaultKeys.dataKeyIdOf(row.sealed()).ifPresent(named::add));
    store.sessions(owner).forEach(row -> VaultKeys.dataKeyIdOf(row.sealed()).ifPresent(named::add));
    store.tasks(owner).forEach(row -> VaultKeys.dataKeyIdOf(row.sealed()).ifPresent(named::add));
    store.everyAsk(owner).forEach(row -> VaultKeys.dataKeyIdOf(row.sealed()).ifPresent(named::add));
    store.runs(owner).forEach(row -> VaultKeys.dataKeyIdOf(row.sealed()).ifPresent(named::add));
    return named;
  }

  /**
   * Moves the owner's helpers, tasks and ended runs off retiring data keys, one row per transaction under the owner lock.
   * Sessions, permissions and open runs aren't moved: they end within seven days, and the old key stays until then. A row that its own key
   * doesn't open is deleted; any other failure keeps it for a later pass.
   */
  public Resealed resealRetiring(UUID owner) {
    int moved = 0;
    int deleted = 0;
    int failed = 0;
    for (Supplier<Moved> one : retiring(owner))
      try {
        switch (transaction.execute(status -> store.lockOwner(owner) ? one.get() : Moved.NOTHING)) {
          case MOVED -> moved++;
          case DELETED -> deleted++;
          case NOTHING -> {
          }
        }
      } catch (RuntimeException failure) {
        // Never log the cause: it may name envelope details.
        failed++;
      }
    if (deleted > 0)
      LOG.warn("{} agent helpers, tasks or run receipts were damaged and are deleted.", deleted);
    return new Resealed(moved, deleted, failed);
  }

  private Set<Supplier<Moved>> retiring(UUID owner) {
    Set<Supplier<Moved>> work = new HashSet<>();
    for (Helper listed : store.helpers(owner))
      if (seals.retiring(owner, listed.sealed()))
        work.add(() -> store.helper(owner, listed.id()).map(this::move).orElse(Moved.NOTHING));
    for (Task listed : store.tasks(owner))
      if (seals.retiring(owner, listed.sealed()))
        work.add(() -> store.task(owner, listed.id()).map(this::move).orElse(Moved.NOTHING));
    for (Run listed : store.runs(owner))
      if (!listed.state().open() && seals.retiring(owner, listed.sealed()))
        work.add(() -> store.run(owner, listed.id()).map(this::move).orElse(Moved.NOTHING));
    return work;
  }

  private Moved move(Helper row) {
    if (!seals.retiring(row.owner(), row.sealed()))
      return Moved.NOTHING;
    byte[] plain = seals.open(HelperSeals.Kind.HELPER, row.owner(), row.id(), row.version(), Helper.BOUND, row.sealed())
      .orElse(null);
    if (plain == null)
      return store.deleteHelper(row.owner(), row.id()) ? Moved.DELETED : Moved.NOTHING;
    long next = row.version() + 1;
    byte[] sealed = seals.seal(HelperSeals.Kind.HELPER, row.owner(), row.id(), next, Helper.BOUND, plain);
    return store.reseal(row, sealed, next) ? Moved.MOVED : Moved.NOTHING;
  }

  private Moved move(Task row) {
    if (!seals.retiring(row.owner(), row.sealed()))
      return Moved.NOTHING;
    byte[] plain = seals.open(HelperSeals.Kind.TASK, row.owner(), row.id(), row.version(), row.bound(), row.sealed())
      .orElse(null);
    if (plain == null)
      return store.delete(row) ? Moved.DELETED : Moved.NOTHING;
    long next = row.version() + 1;
    byte[] sealed = seals.seal(HelperSeals.Kind.TASK, row.owner(), row.id(), next, row.bound(), plain);
    var moved = new Task(row.id(), row.owner(), row.helper(), row.state(), sealed, next, row.reportedAt(),
      row.allowedAt());
    return store.update(moved, row.version()) ? Moved.MOVED : Moved.NOTHING;
  }

  private Moved move(Run row) {
    if (row.state().open() || !seals.retiring(row.owner(), row.sealed()))
      return Moved.NOTHING;
    RunPlan plan = seals.plan(row).orElse(null);
    if (plan == null)
      return store.delete(row) ? Moved.DELETED : Moved.NOTHING;
    Run next = row.in(row.state(), null, row.approvedAt(), row.releasedAt(), row.endedAt());
    return store.update(seals.seal(next, plan), row.version()) ? Moved.MOVED : Moved.NOTHING;
  }
}
