package dev.keynest.manager.vault;

import dev.keynest.manager.anchor.AnchorChange;
import dev.keynest.manager.anchor.AnchorItemState;
import dev.keynest.manager.anchor.AnchorLog;
import dev.keynest.manager.anchor.AnchorLogException;
import dev.keynest.manager.anchor.AnchorRecord;
import dev.keynest.manager.anchor.AnchorState;
import dev.keynest.manager.config.VaultKeyProperties;
import dev.keynest.manager.keyring.KeyringRuntime;

import jakarta.persistence.EntityManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.orm.jpa.JpaDialect;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The rollback anchor's write order (ADR-0025 §2): every transaction that inserts, updates or deletes vault items appends
 * a {@code pending} or {@code delete} record per changed item to the owner's log before it commits, and a
 * {@code commit} or {@code abort} record once the outcome is known. All of it runs under one process-wide writer lock,
 * taken before step 1 and released when the transaction completes, so no two anchored writes overlap.
 *
 * <ul>
 * <li><b>Step 1, before the commit.</b> The transaction is flushed, then each changed item's new state (generation,
 * envelope digest, details digest) is compared with the user's anchor. Items whose state did not change get no record.
 * The records of one user are written with one {@code fsync}. Any failure refuses the write: the transaction rolls back
 * and {@link VaultAnchorUnavailable} reaches the caller.</li>
 * <li><b>Step 3, after a commit.</b> One {@code commit} record per item. If that append fails, the commit already
 * happened: the process remembers the new states, accepts only them, and {@link VaultWriteUncertain} tells the caller
 * the write is uncertain.</li>
 * <li><b>Step 3, after a rollback.</b> One {@code abort} record per item. A failure is logged; the pending records stay
 * and are resolved by the next write for that user.</li>
 * <li><b>Outcome unknown.</b> Nothing is appended and the pending records stay.</li>
 * </ul>
 *
 * <p>
 * <b>Reconciliation.</b> At startup, and before a user's next write when their log could not be written or still has
 * pending records, each unresolved record is compared with the committed row: the new state gets {@code commit}, the old
 * state (or no row for a new item) gets {@code abort}, and anything else refuses. An item whose commit is known to have
 * succeeded accepts only its new state.
 *
 * <p>
 * <b>When it is on.</b> The anchor follows the keyring (D21): with {@code keynest.keyring.enabled=false} it is off, the
 * startup log says rollback detection is off, and {@code keynest.vault.anchor.enabled=true} refuses startup. With the
 * keyring on it is off until {@code keynest.vault.anchor.enabled=true}, which is not the default before the first slice
 * is complete. When it is on, startup verifies every log and refuses users whose items exist without a log, because the
 * first anchor of an existing installation is not available yet. For the same reason startup refuses rows, outside
 * pending records, that differ from their owner's anchor (created, changed or deleted while the anchor was off, or rolled
 * back). A user with no items gets a log at their first write.
 * The checks of rows against the anchor at read come in a later change.
 */
@Component
public class VaultAnchor {

  static final String KEYRING_OFF = "rollback anchor refused: keynest.vault.anchor.enabled=true needs the keyring "
    + "(keynest.keyring.enabled=true)";
  static final String MISSING_LOGS = "rollback anchor refused: %d users have vault items but no anchor log";
  static final String MISMATCH = "rollback anchor refused: a vault row matches neither state of its pending anchor "
    + "record";
  static final String STALE = "rollback anchor refused: %d vault items differ from their owner's anchor log";

  private static final Logger log = LoggerFactory.getLogger(VaultAnchor.class);
  private static final Duration LOCK_WAIT = Duration.ofSeconds(30);

  private final AnchorLog logs;
  private final JdbcTemplate jdbc;
  private final TransactionTemplate committedReads;
  private final EntityManager em;
  private final JpaDialect dialect;
  private final ReentrantLock writer = new ReentrantLock();
  /** Each user's anchor as this process knows it. Guarded by {@link #writer}. */
  private final Map<UUID, AnchorState> states = new HashMap<>();
  /**
   * Changes whose commit succeeded but whose {@code commit} record could not be appended, per user. Only these states
   * are accepted for those items until the next append records them. Guarded by {@link #writer}.
   */
  private final Map<UUID, Map<UUID, AnchorChange>> committedUnrecorded = new HashMap<>();
  /** Users whose log must be read again before their next write: a step 3 append failed. Guarded by {@link #writer}. */
  private final Set<UUID> reload = new HashSet<>();
  private volatile Faults faults = step -> {
  };
  private volatile Duration lockWait = LOCK_WAIT;

  public VaultAnchor(VaultKeyProperties properties, KeyringRuntime keyring, JdbcTemplate jdbc,
    PlatformTransactionManager transactions, EntityManager em) {
    this.jdbc = jdbc;
    this.em = em;
    this.dialect = transactions instanceof JpaTransactionManager jpa ? jpa.getJpaDialect() : null;
    this.committedReads = new TransactionTemplate(transactions);
    committedReads.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    committedReads.setReadOnly(true);
    Optional<AnchorLog> anchorLog = keyring.anchorLog();
    boolean requested = properties.getAnchor().requested();
    if (anchorLog.isEmpty()) {
      if (requested)
        throw new IllegalStateException(KEYRING_OFF);
      log.warn("Rollback detection is off: the rollback anchor needs the keyring, which is switched off (ADR-0025)");
      this.logs = null;
      return;
    }
    if (!requested) {
      log.info("Rollback detection is off: keynest.vault.anchor.enabled is not true (ADR-0025)");
      this.logs = null;
      return;
    }
    this.logs = anchorLog.get();
    start();
    log.info("Rollback anchor on: {} user logs verified (ADR-0025)", states.size());
  }

  /** Whether vault writes are recorded in the anchor. */
  public boolean enabled() {
    return logs != null;
  }

  /** Loads and verifies every log and resolves pending records left by a crash; refuses startup when it cannot. */
  private void start() {
    writer.lock();
    try {
      for (UUID user : logs.users())
        states.put(user,
          logs.load(user).orElseThrow(() -> new AnchorLogException(AnchorLogException.Reason.UNWRITABLE)));
      Map<UUID, Map<UUID, AnchorItemState>> rows = new HashMap<>();
      jdbc.query("SELECT " + VaultAnchorRow.COLUMNS + " FROM vault_items", result -> {
        VaultAnchorRow row = VaultAnchorRow.read(result);
        rows.computeIfAbsent(row.userId(), user -> new HashMap<>()).put(row.id(), row.state());
      });
      long missing = rows.keySet().stream().filter(owner -> !states.containsKey(owner)).count();
      if (missing > 0)
        throw new IllegalStateException(MISSING_LOGS.formatted(missing));
      long stale = 0;
      for (Map.Entry<UUID, AnchorState> user : states.entrySet())
        stale += stale(user.getValue(), rows.getOrDefault(user.getKey(), Map.of()));
      if (stale > 0)
        throw new IllegalStateException(STALE.formatted(stale));
      for (UUID user : new ArrayList<>(states.keySet()))
        reconcile(user, states.get(user), this::committedRowsNow);
    } finally {
      writer.unlock();
    }
  }

  /**
   * The user's rows that differ from their anchor, outside pending records (which reconciliation resolves). Every write
   * while the anchor is on keeps each row equal to its anchored state, so a difference was made while the anchor was off,
   * or is a rollback; either way the anchor cannot vouch for that user until the re-anchor step (ADR-0025 §4).
   */
  private static long stale(AnchorState state, Map<UUID, AnchorItemState> rows) {
    Map<UUID, AnchorChange> intents = state.intents();
    long stale = rows.entrySet().stream().filter(row -> !intents.containsKey(row.getKey()))
      .filter(row -> !state.item(row.getKey()).map(row.getValue()::equals).orElse(false)).count();
    stale += state.items().keySet().stream().filter(id -> !intents.containsKey(id) && !rows.containsKey(id)).count();
    return stale;
  }

  /** Enlists the current read-write transaction, once, before anything it changes is flushed. */
  void enlist() {
    if (logs == null || !TransactionSynchronizationManager.isActualTransactionActive()
      || TransactionSynchronizationManager.isCurrentTransactionReadOnly())
      return;
    if (unit().isEmpty())
      TransactionSynchronizationManager.registerSynchronization(new Unit());
  }

  /** The flush inserted or updated {@code item}. */
  void written(VaultItem item) {
    if (logs != null)
      requireOpenUnit().changes.put(item.getId(), new Change(item.getUserId(), item));
  }

  /** The flush deleted {@code item}. */
  void removed(VaultItem item) {
    if (logs != null)
      requireOpenUnit().changes.put(item.getId(), new Change(item.getUserId(), null));
  }

  private Unit requireOpenUnit() {
    Unit unit = unit().orElseThrow(VaultAnchorUnavailable::new);
    if (unit.prepared)
      throw new VaultAnchorUnavailable();
    return unit;
  }

  private Optional<Unit> unit() {
    if (!TransactionSynchronizationManager.isSynchronizationActive())
      return Optional.empty();
    for (TransactionSynchronization synchronization : TransactionSynchronizationManager.getSynchronizations())
      if (synchronization instanceof Unit unit && unit.anchor() == this)
        return Optional.of(unit);
    return Optional.empty();
  }

  /**
   * The user's anchor, loaded again after a failed append, with pending records from earlier transactions resolved.
   * Holds {@link #writer}.
   */
  private AnchorState current(UUID user) {
    AnchorState state = states.get(user);
    if (state == null) {
      // Startup loaded every log and refused items without one, and every write since went through here: a user this
      // process has no log for has no items.
      state = logs.create(user);
      states.put(user, state);
      return state;
    }
    if (state.broken() || reload.remove(user)) {
      state = logs.load(user).orElseThrow(() -> new AnchorLogException(AnchorLogException.Reason.UNWRITABLE));
      states.put(user, state);
    }
    return reconcile(user, state, this::committedRowsInNewTransaction);
  }

  /**
   * Resolves the user's pending records against the committed rows and records the commits this process knows of. Holds
   * {@link #writer}.
   */
  private AnchorState reconcile(UUID user, AnchorState state, RowReader rows) {
    Map<UUID, AnchorChange> intents = state.intents();
    Map<UUID, AnchorChange> known = committedUnrecorded.getOrDefault(user, Map.of());
    if (intents.isEmpty() && known.isEmpty())
      return state;
    Set<UUID> ids = new HashSet<>(intents.keySet());
    ids.addAll(known.keySet());
    Map<UUID, AnchorItemState> committed = rows.read(user, ids);
    List<AnchorRecord> records = new ArrayList<>();
    for (Map.Entry<UUID, AnchorChange> intent : new TreeMap<>(intents).entrySet()) {
      UUID id = intent.getKey();
      AnchorItemState row = committed.get(id);
      boolean isNew = matches(intent.getValue(), row);
      boolean isOld = row == null ? state.item(id).isEmpty() : state.item(id).map(row::equals).orElse(false);
      if (known.containsKey(id) && !(isNew && intent.getValue().equals(known.get(id))))
        throw new VaultAnchorRefusal(MISMATCH);
      if (isNew)
        records.add(new AnchorRecord.Commit(id));
      else if (isOld)
        records.add(new AnchorRecord.Abort(id));
      else
        throw new VaultAnchorRefusal(MISMATCH);
    }
    // A known commit with no pending record left: its commit record reached the file before the append failed.
    for (Map.Entry<UUID, AnchorChange> change : known.entrySet())
      if (!intents.containsKey(change.getKey())
        && !matches(change.getValue(), state.item(change.getKey()).orElse(null)))
        throw new VaultAnchorRefusal(MISMATCH);
    logs.append(state, records);
    committedUnrecorded.remove(user);
    return state;
  }

  private static boolean matches(AnchorChange change, AnchorItemState state) {
    return change.removes() ? state == null : change.next().orElseThrow().equals(state);
  }

  private Map<UUID, AnchorItemState> committedRowsInNewTransaction(UUID user, Collection<UUID> ids) {
    return committedReads.execute(status -> committedRowsNow(user, ids));
  }

  private Map<UUID, AnchorItemState> committedRowsNow(UUID user, Collection<UUID> ids) {
    Map<UUID, AnchorItemState> rows = new HashMap<>();
    for (UUID id : ids)
      jdbc.query("SELECT " + VaultAnchorRow.COLUMNS + " FROM vault_items WHERE id = ?", result -> {
        VaultAnchorRow row = VaultAnchorRow.read(result);
        // A row owned by someone else is not this user's item.
        if (row.userId().equals(user))
          rows.put(id, row.state());
      }, id);
    return rows;
  }

  void faults(Faults faults) {
    this.faults = faults;
  }

  /** Test seam: how long a write waits for the writer lock before it is refused. */
  void lockWait(Duration wait) {
    this.lockWait = wait;
  }

  /** Test seam: the process-wide writer lock, to check it is released and to hold it from another thread. */
  ReentrantLock writerLock() {
    return writer;
  }

  /** Test seam: runs before each append of the write order, which a test can make fail. */
  @FunctionalInterface
  interface Faults {
    void before(Step step);
  }

  enum Step {
    PENDING, COMMIT, ABORT
  }

  @FunctionalInterface
  private interface RowReader {
    Map<UUID, AnchorItemState> read(UUID user, Collection<UUID> ids);
  }

  /** One item the transaction changed: its owner and the managed entity, or {@code null} when it was deleted. */
  private record Change(UUID user, VaultItem item) {
  }

  /** A refusal whose fixed message names the reason, for logs and startup; callers see it as unavailable. */
  static final class VaultAnchorRefusal extends IllegalStateException {
    VaultAnchorRefusal(String message) {
      super(message);
    }
  }

  /** The anchor's part in one read-write transaction. */
  private final class Unit implements TransactionSynchronization {

    private final Map<UUID, Change> changes = new LinkedHashMap<>();
    /** Item IDs with an unresolved record appended in step 1, per user. */
    private final Map<UUID, List<UUID>> appended = new TreeMap<>();
    private final Map<UUID, Map<UUID, AnchorChange>> intended = new HashMap<>();
    private boolean prepared;
    /** Whether this transaction holds {@link #writer}; it is released in {@link #afterCompletion}. */
    private final AtomicBoolean locked = new AtomicBoolean();

    VaultAnchor anchor() {
      return VaultAnchor.this;
    }

    @Override
    public void beforeCommit(boolean readOnly) {
      if (readOnly)
        return;
      // JpaTransactionManager flushes inside its commit, after this hook: flush now so every change is known here.
      try {
        em.flush();
      } catch (RuntimeException failure) {
        throw translated(failure);
      }
      prepared = true;
      if (changes.isEmpty())
        return;
      Map<UUID, Map<UUID, AnchorChange>> byUser = new TreeMap<>();
      for (Map.Entry<UUID, Change> change : changes.entrySet()) {
        Change value = change.getValue();
        AnchorChange next = value.item() == null
          ? AnchorChange.removal()
          : AnchorChange.to(VaultAnchorRow.of(value.item()).state());
        byUser.computeIfAbsent(value.user(), user -> new TreeMap<>()).put(change.getKey(), next);
      }
      lock();
      try {
        for (Map.Entry<UUID, Map<UUID, AnchorChange>> user : byUser.entrySet())
          intend(user.getKey(), user.getValue());
      } catch (VaultAnchorUnavailable refused) {
        throw refused;
      } catch (RuntimeException failure) {
        log.warn("Vault write refused: the rollback anchor could not record it ({})", reason(failure));
        throw new VaultAnchorUnavailable(failure);
      }
    }

    private void intend(UUID user, Map<UUID, AnchorChange> changes) {
      AnchorState state = current(user);
      List<AnchorRecord> records = new ArrayList<>();
      List<UUID> ids = new ArrayList<>();
      for (Map.Entry<UUID, AnchorChange> change : changes.entrySet()) {
        UUID id = change.getKey();
        Optional<AnchorItemState> anchored = state.item(id);
        if (change.getValue().removes()) {
          // An item created and deleted in this transaction was never anchored.
          if (anchored.isEmpty())
            continue;
          records.add(new AnchorRecord.Delete(id));
        } else {
          if (anchored.isPresent() && anchored.get().equals(change.getValue().next().orElseThrow()))
            continue;
          records.add(new AnchorRecord.Pending(id, change.getValue().next().orElseThrow()));
        }
        ids.add(id);
      }
      if (records.isEmpty())
        return;
      faults.before(Step.PENDING);
      logs.append(state, records);
      appended.put(user, ids);
      Map<UUID, AnchorChange> recorded = new HashMap<>();
      for (UUID id : ids)
        recorded.put(id, changes.get(id));
      intended.put(user, recorded);
    }

    private void lock() {
      try {
        if (!writer.tryLock(lockWait.toNanos(), TimeUnit.NANOSECONDS))
          throw new VaultAnchorUnavailable();
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw new VaultAnchorUnavailable();
      }
      locked.set(true);
    }

    /**
     * Throws {@link VaultWriteUncertain} when a commit record fails, which stops Spring from calling later
     * {@code afterCommit} callbacks of the same transaction. No other one exists; a new one must not depend on running
     * after this.
     */
    @Override
    public void afterCommit() {
      boolean uncertain = false;
      for (Map.Entry<UUID, List<UUID>> user : appended.entrySet()) {
        try {
          faults.before(Step.COMMIT);
          logs.append(states.get(user.getKey()),
            user.getValue().stream().<AnchorRecord>map(AnchorRecord.Commit::new).toList());
        } catch (RuntimeException failure) {
          // The commit happened: keep the new states and accept only them until an append records them.
          committedUnrecorded.computeIfAbsent(user.getKey(), id -> new HashMap<>()).putAll(intended.get(user.getKey()));
          reload.add(user.getKey());
          log.warn("Vault write committed but the rollback anchor could not record it ({})", reason(failure));
          uncertain = true;
        }
      }
      if (uncertain)
        throw new VaultWriteUncertain();
    }

    @Override
    public void afterCompletion(int status) {
      try {
        if (status == STATUS_ROLLED_BACK)
          for (Map.Entry<UUID, List<UUID>> user : appended.entrySet()) {
            try {
              faults.before(Step.ABORT);
              logs.append(states.get(user.getKey()),
                user.getValue().stream().<AnchorRecord>map(AnchorRecord.Abort::new).toList());
            } catch (RuntimeException failure) {
              // The pending records stay; the user's next write resolves them against the rows.
              reload.add(user.getKey());
              log.warn("Vault write rolled back but the rollback anchor could not record it ({})", reason(failure));
            }
          }
      } finally {
        if (locked.getAndSet(false))
          writer.unlock();
      }
    }
  }

  /** The exception the transaction manager would have raised for a failed flush at commit. */
  private RuntimeException translated(RuntimeException failure) {
    DataAccessException translated = dialect == null ? null : dialect.translateExceptionIfPossible(failure);
    return translated == null ? failure : translated;
  }

  private static String reason(RuntimeException failure) {
    if (failure instanceof AnchorLogException anchor)
      return anchor.reason().name();
    if (failure instanceof VaultAnchorRefusal)
      return failure.getMessage();
    return failure.getClass().getSimpleName();
  }
}
