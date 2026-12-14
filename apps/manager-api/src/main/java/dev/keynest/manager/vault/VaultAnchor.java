package dev.keynest.manager.vault;

import dev.keynest.manager.anchor.AnchorChange;
import dev.keynest.manager.anchor.AnchorConfirmation;
import dev.keynest.manager.anchor.AnchorItemState;
import dev.keynest.manager.anchor.AnchorLog;
import dev.keynest.manager.anchor.AnchorLogException;
import dev.keynest.manager.anchor.AnchorRecord;
import dev.keynest.manager.anchor.AnchorResigning;
import dev.keynest.manager.anchor.AnchorState;
import dev.keynest.manager.config.VaultKeyProperties;
import dev.keynest.manager.keyring.KeyringRuntime;
import dev.keynest.manager.security.SecurityEventLogger;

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

import javax.sql.DataSource;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Predicate;
import java.util.function.Supplier;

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
 * startup log says rollback detection is off, and an explicit {@code keynest.vault.anchor.enabled=true} refuses startup.
 * With the keyring on it is on unless {@code keynest.vault.anchor.enabled=false} (ADR-0025 "On by default"). A new
 * installation, with no vault rows, starts its logs at each user's first write. When it is on, startup verifies every log
 * and compares every row with its owner's anchor. Rows the anchor
 * cannot vouch for (items of a user with no log, which is how an existing installation starts; items of a log the keyring
 * cannot verify; rows created, changed or deleted while the anchor was off, or rolled back) refuse startup with the
 * counts per {@link Mismatch} kind and a one-time confirmation code in the state directory, never in the log. Starting
 * once with {@code keynest.vault.anchor.reanchor} set to that code, while the same rows still differ in the same way,
 * makes the database as it is then the anchor of the users concerned (ADR-0025 §4). A user with no items gets a log at
 * their first write.
 *
 * <p>
 * <b>Checks at read (ADR-0025 "When it is checked").</b> Every item loaded through the entity (reveal, detail, update,
 * delete, export, restore comparison, the duplicate check, reseals) is compared with its owner's anchor by
 * {@link #loaded}: generation, envelope digest and details digest. List projections, which hold no envelope, are compared
 * by generation and details digest ({@link #checkListed}), and the items an anchor holds whose rows are gone are counted
 * ({@link #missing}). A row matches when it equals the anchored state, the new state of a pending record, a commit this
 * process knows happened, or a change its own transaction made. Anything else is checked again under the writer lock: the
 * read is served only when a fresh committed read is accepted and the read saw that same state or one of the last states
 * a write replaced within {@link #SUPERSEDED_KEEP}, so a read whose snapshot predates a concurrent commit is not mistaken
 * for a rollback, and a row put back and restored before the recheck is not served. A row that still differs is a mismatch: the read is refused with {@link VaultItemUnavailable}, or, in a list, the item
 * is marked unavailable, and a security event names the item and the {@link Mismatch} kind once per process.
 */
@Component
public class VaultAnchor implements AnchorResigning {

  static final String KEYRING_OFF = "rollback anchor refused: keynest.vault.anchor.enabled=true needs the keyring "
    + "(keynest.keyring.enabled=true)";
  static final String MISMATCH = "rollback anchor refused: a vault row matches neither state of its pending anchor "
    + "record";
  static final String REFUSED = "rollback anchor refused: the database differs from the anchor (%s). Starting once "
    + "with keynest.vault.anchor.reanchor set to the one-time code in %s accepts the database as it is now "
    + "(ADR-0025 §4)";
  static final String WRONG_CODE = "rollback anchor refused: keynest.vault.anchor.reanchor does not match what differs "
    + "now (%s). The code for what differs now is in %s; remove the setting or replace it with that code (ADR-0025 §4)";
  static final String NOTHING_TO_REANCHOR = "rollback anchor refused: keynest.vault.anchor.reanchor is set, but the "
    + "database matches the anchor; remove the setting (ADR-0025 §4)";
  private static final String FRESH_ROW = "SELECT " + VaultAnchorRow.COLUMNS + " FROM vault_items WHERE id = ?";
  /** The mismatches a list read collects instead of refusing, on this thread; {@code null} outside a list read. */
  private static final ThreadLocal<Map<UUID, Mismatch>> LISTING = new ThreadLocal<>();

  private static final Logger log = LoggerFactory.getLogger(VaultAnchor.class);
  private static final Duration LOCK_WAIT = Duration.ofSeconds(30);

  private final AnchorLog logs;
  private final JdbcTemplate jdbc;
  private final TransactionTemplate committedReads;
  private final EntityManager em;
  private final JpaDialect dialect;
  private final SecurityEventLogger events;
  private final ReentrantLock writer = new ReentrantLock();
  /**
   * Each user's anchor as this process knows it. Changed only under {@link #writer}; read checks read it without the
   * lock ({@link AnchorState} is synchronized).
   */
  private final Map<UUID, AnchorState> states = new ConcurrentHashMap<>();
  /**
   * Changes whose commit succeeded but whose {@code commit} record could not be appended, per user, as immutable maps.
   * Only these states are accepted for those items until the next append records them. Changed only under
   * {@link #writer}.
   */
  private final Map<UUID, Map<UUID, AnchorChange>> committedUnrecorded = new ConcurrentHashMap<>();
  /** Users whose log must be read again before their next write: a step 3 append failed. Changed under {@link #writer}. */
  private final Set<UUID> reload = ConcurrentHashMap.newKeySet();
  /**
   * States the anchor vouched for until a write replaced them in the last {@link #SUPERSEDED_KEEP}, per item, newest
   * last ({@code null}: no row yet). A read whose statement or snapshot began before that write may still see one; no
   * other state passes the recheck. Changed only under {@link #writer}.
   */
  private final Map<UUID, List<Superseded>> superseded = new ConcurrentHashMap<>();
  /** Item and kind pairs already named in a security event, so a list read again does not repeat them. */
  private final Set<String> reported = ConcurrentHashMap.newKeySet();
  private volatile Faults faults = step -> {
  };
  private volatile Duration lockWait = LOCK_WAIT;

  public VaultAnchor(VaultKeyProperties properties, KeyringRuntime keyring, JdbcTemplate jdbc,
    PlatformTransactionManager transactions, EntityManager em, SecurityEventLogger events) {
    this.jdbc = jdbc;
    this.events = events;
    this.em = em;
    this.dialect = transactions instanceof JpaTransactionManager jpa ? jpa.getJpaDialect() : null;
    this.committedReads = new TransactionTemplate(transactions);
    committedReads.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    committedReads.setReadOnly(true);
    Optional<AnchorLog> anchorLog = keyring.anchorLog();
    boolean requested = properties.getAnchor().requested();
    if (anchorLog.isEmpty()) {
      if (properties.getAnchor().explicit())
        throw new IllegalStateException(KEYRING_OFF);
      log.warn("Rollback detection is off: the rollback anchor needs the keyring, which is switched off (ADR-0025)");
      if (properties.getAnchor().reanchorCode() != null)
        log.warn("keynest.vault.anchor.reanchor is ignored while the rollback anchor is off; remove it (ADR-0025)");
      this.logs = null;
      return;
    }
    if (!requested) {
      log.warn("Rollback detection is off: keynest.vault.anchor.enabled=false (ADR-0025)");
      if (properties.getAnchor().reanchorCode() != null)
        log.warn("keynest.vault.anchor.reanchor is ignored while the rollback anchor is off; remove it (ADR-0025)");
      this.logs = null;
      return;
    }
    this.logs = anchorLog.get();
    start(properties.getAnchor().reanchorCode());
    log.info("Rollback anchor on: {} user logs verified (ADR-0025)", states.size());
  }

  /** Whether vault writes are recorded in the anchor. */
  public boolean enabled() {
    return logs != null;
  }

  /**
   * Loads and verifies every log, compares every row with its owner's anchor and resolves pending records left by a
   * crash. What the anchor cannot vouch for refuses startup with a confirmation code (ADR-0025 §4), unless
   * {@code reanchor} is that code for what is found now: then the database as it is now becomes the affected users'
   * anchor. A log that is tampered with or malformed refuses startup without a code.
   */
  private void start(String reanchor) {
    writer.lock();
    try {
      Set<UUID> unverifiable = new TreeSet<>();
      for (UUID user : logs.users()) {
        try {
          states.put(user,
            logs.load(user).orElseThrow(() -> new AnchorLogException(AnchorLogException.Reason.UNWRITABLE)));
        } catch (AnchorLogException e) {
          if (e.reason() != AnchorLogException.Reason.UNVERIFIABLE)
            throw e;
          unverifiable.add(user);
        }
      }
      Map<UUID, Map<UUID, AnchorItemState>> rows = new HashMap<>();
      jdbc.query("SELECT " + VaultAnchorRow.COLUMNS + " FROM vault_items", result -> {
        VaultAnchorRow row = VaultAnchorRow.read(result);
        rows.computeIfAbsent(row.userId(), user -> new HashMap<>()).put(row.id(), row.state());
      });
      Differences differences = differences(rows, unverifiable);
      AnchorConfirmation confirmation = logs.confirmation();
      if (differences.set.isEmpty()) {
        if (reanchor != null)
          throw new IllegalStateException(NOTHING_TO_REANCHOR);
        confirmation.remove();
        reconcileAll();
        return;
      }
      String code = confirmation.code(differences.set);
      if (reanchor != null && AnchorConfirmation.matches(code, reanchor)) {
        reanchor(differences, rows);
        confirmation.remove();
        reconcileAll();
        return;
      }
      Path file = confirmation.issue(code);
      throw new IllegalStateException((reanchor == null ? REFUSED : WRONG_CODE).formatted(differences.summary(), file));
    } finally {
      writer.unlock();
    }
  }

  private void reconcileAll() {
    for (UUID user : new ArrayList<>(states.keySet()))
      reconcile(user, states.get(user), this::committedRowsNow);
  }

  /**
   * Replaces each affected user's log with one snapshot of their rows as they are now, continuing a verified log's
   * numbering. If a replacement fails, the users already done keep their new log; the next start finds only the rest,
   * so their code differs.
   */
  private void reanchor(Differences differences, Map<UUID, Map<UUID, AnchorItemState>> rows) {
    // Logged before any log changes, so a replacement that fails part-way still leaves a record of the attempt.
    log.warn("Rollback anchor confirmation code accepted: re-anchoring {} users ({}) (ADR-0025)",
      differences.set.users().size(), differences.summary());
    for (UUID user : differences.set.users()) {
      AnchorState old = states.get(user);
      long next = old == null ? 0 : old.lastSequence() + 1;
      states.put(user, logs.replace(user, next, rows.getOrDefault(user, Map.of())));
    }
    int users = differences.set.users().size();
    Map<Mismatch, Long> kinds = new EnumMap<>(Mismatch.class);
    for (Mismatch kind : Mismatch.values())
      kinds.put(kind, differences.kinds.getOrDefault(kind, 0L));
    events.recordAnchorReanchor(users, differences.items(), kinds, differences.noLog, differences.unverifiable);
    log.warn("Rollback anchor re-anchored: the database as it is now is the anchor for {} users ({}) (ADR-0025)", users,
      differences.summary());
  }

  /**
   * Every row the anchor cannot vouch for, per user: all rows of a user with no log or with a log the keyring cannot
   * verify (and that user even with no rows), and for every other user the rows that differ from their anchor, a
   * pending record's item included when the row matches neither of its states.
   */
  private Differences differences(Map<UUID, Map<UUID, AnchorItemState>> rows, Set<UUID> unverifiable) {
    Differences differences = new Differences();
    Set<UUID> users = new TreeSet<>(rows.keySet());
    users.addAll(states.keySet());
    users.addAll(unverifiable);
    for (UUID user : users) {
      Map<UUID, AnchorItemState> owned = rows.getOrDefault(user, Map.of());
      AnchorState state = states.get(user);
      if (state == null) {
        if (unverifiable.contains(user)) {
          differences.set.unverifiableLog(user, logs.fileDigest(user));
          differences.unverifiable++;
        } else {
          differences.set.noLog(user);
          differences.noLog++;
        }
        for (Map.Entry<UUID, AnchorItemState> row : new TreeMap<>(owned).entrySet())
          differences.add(user, row.getKey(), Mismatch.UNKNOWN, row.getValue());
        continue;
      }
      Map<UUID, Mismatch> found = stale(state, owned);
      if (found.isEmpty())
        continue;
      differences.set.verifiedLog(state);
      for (Map.Entry<UUID, Mismatch> item : found.entrySet()) {
        AnchorItemState row = owned.get(item.getKey());
        differences.add(user, item.getKey(), item.getValue(),
          row != null ? row : state.item(item.getKey()).orElseThrow());
      }
    }
    return differences;
  }

  /**
   * The user's items whose row the anchor cannot vouch for, by kind. Every write while the anchor is on keeps each row
   * equal to its anchored state, or to a pending record's next state, so a difference was made while the anchor was
   * off, or is a rollback.
   */
  private static Map<UUID, Mismatch> stale(AnchorState state, Map<UUID, AnchorItemState> rows) {
    Map<UUID, AnchorChange> intents = state.intents();
    Map<UUID, AnchorItemState> anchored = state.items();
    Set<UUID> ids = new TreeSet<>(rows.keySet());
    ids.addAll(anchored.keySet());
    ids.addAll(intents.keySet());
    Map<UUID, Mismatch> found = new TreeMap<>();
    for (UUID id : ids) {
      AnchorItemState row = rows.get(id);
      AnchorItemState old = anchored.get(id);
      if (Objects.equals(row, old))
        continue;
      AnchorChange intent = intents.get(id);
      if (intent != null && matches(intent, row))
        continue;
      found.put(id, kind(old, row == null ? null : row.generation()));
    }
    return found;
  }

  /** What a start found that the anchor cannot vouch for, and the counts it reports. */
  private static final class Differences {
    private final AnchorConfirmation.MismatchSet set = new AnchorConfirmation.MismatchSet();
    private final Map<Mismatch, Long> kinds = new EnumMap<>(Mismatch.class);
    private int noLog;
    private int unverifiable;

    void add(UUID user, UUID item, Mismatch kind, AnchorItemState state) {
      set.item(user, item, kind.code(), state);
      kinds.merge(kind, 1L, Long::sum);
    }

    long items() {
      return kinds.values().stream().mapToLong(Long::longValue).sum();
    }

    String summary() {
      return VaultAnchor.summary(kinds) + "; users without a log=" + noLog + ", unverifiable logs=" + unverifiable;
    }
  }

  /** Counts per kind in a fixed order, every kind named: {@code older=0, newer=1, ...}. */
  static String summary(Map<Mismatch, Long> kinds) {
    List<String> parts = new ArrayList<>();
    for (Mismatch kind : Mismatch.values())
      parts.add(kind.label() + "=" + kinds.getOrDefault(kind, 0L));
    return String.join(", ", parts);
  }

  /** How long a state replaced by a write still counts for reads that began before it. */
  static final Duration SUPERSEDED_KEEP = Duration.ofSeconds(60);
  /** How many replaced states per item count within {@link #SUPERSEDED_KEEP}, newest first. */
  private static final int SUPERSEDED_MAX = 4;

  /** How a row differs from the anchored state; {@code generation} is {@code null} when the row is gone. */
  private static Mismatch kind(AnchorItemState anchored, Long generation) {
    if (generation == null)
      return Mismatch.MISSING;
    if (anchored == null)
      return Mismatch.UNKNOWN;
    if (generation < anchored.generation())
      return Mismatch.OLDER;
    return generation > anchored.generation() ? Mismatch.NEWER : Mismatch.CHANGED;
  }

  /**
   * An item was loaded through the entity: checks it against its owner's anchor. A mismatch refuses the read with
   * {@link VaultItemUnavailable}, or, inside {@link #listing}, is collected for the list to mark.
   */
  void loaded(VaultItem item) {
    enlist();
    if (logs == null || writtenHere(item.getId()))
      return;
    UUID id = item.getId();
    check(item.getUserId(), id, Seen.of(VaultAnchorRow.of(item).state())).ifPresent(kind -> {
      Map<UUID, Mismatch> listing = LISTING.get();
      if (listing == null)
        throw new VaultItemUnavailable();
      listing.put(id, kind);
    });
  }

  /**
   * Runs a list read: items it loads that differ from the anchor are put in {@code mismatches} instead of refusing the
   * read, so the list can show them as unavailable.
   */
  <T> T listing(Map<UUID, Mismatch> mismatches, Supplier<T> read) {
    Map<UUID, Mismatch> outer = LISTING.get();
    LISTING.set(mismatches);
    try {
      return read.get();
    } finally {
      if (outer == null)
        LISTING.remove();
      else
        LISTING.set(outer);
    }
  }

  /**
   * Checks rows a list projection read, which hold no envelope (its {@code envelope} is {@code null}), by generation and
   * details digest. Returns the mismatched ones by item ID.
   */
  Map<UUID, Mismatch> checkListed(UUID user, Collection<VaultAnchorRow> rows) {
    Map<UUID, Mismatch> mismatches = new HashMap<>();
    if (logs == null)
      return mismatches;
    for (VaultAnchorRow row : rows)
      check(user, row.id(), Seen.listed(row.generation(), row.detailsDigest()))
        .ifPresent(kind -> mismatches.put(row.id(), kind));
    return mismatches;
  }

  /**
   * The items the user's anchor holds whose rows are gone. {@code rowIds} are all of the user's rows the caller read;
   * each candidate is checked again against a fresh read, so a delete committed after the caller's snapshot is not
   * counted.
   */
  List<UUID> missing(UUID user, Collection<UUID> rowIds) {
    List<UUID> missing = new ArrayList<>();
    AnchorState state = logs == null ? null : states.get(user);
    if (state == null)
      return missing;
    Set<UUID> candidates = new HashSet<>(state.items().keySet());
    committedUnrecorded.getOrDefault(user, Map.of()).forEach((id, change) -> {
      if (!change.removes())
        candidates.add(id);
    });
    candidates.removeAll(Set.copyOf(rowIds));
    for (UUID id : new TreeSet<>(candidates))
      if (check(user, id, null).isPresent())
        missing.add(id);
    return missing;
  }

  /** Whether the current transaction itself inserted, updated or deleted the item, which its own records cover. */
  private boolean writtenHere(UUID id) {
    return unit().map(unit -> unit.changes.containsKey(id)).orElse(false);
  }

  /** A read saw {@code seen} ({@code null}: no row) of the item: the kind of mismatch, if any, reported once. */
  private Optional<Mismatch> check(UUID user, UUID id, Seen seen) {
    if (accepts(user, id, seen))
      return Optional.empty();
    Optional<Mismatch> kind = recheck(user, id, seen);
    kind.ifPresent(found -> report(id, found));
    return kind;
  }

  /** Whether {@code seen} is a state the anchor vouches for. Safe without the lock: a race only sends it to recheck. */
  private boolean accepts(UUID user, UUID id, Seen seen) {
    AnchorChange known = committedUnrecorded.getOrDefault(user, Map.of()).get(id);
    if (known != null)
      return matches(known, seen);
    AnchorState state = states.get(user);
    if (state == null)
      return seen == null;
    Optional<AnchorItemState> anchored = state.item(id);
    if (seen == null ? anchored.isEmpty() : anchored.map(seen::matches).orElse(false))
      return true;
    return state.intent(id).map(intent -> matches(intent, seen)).orElse(false);
  }

  private static boolean matches(AnchorChange change, Seen seen) {
    return change.removes() ? seen == null : seen != null && seen.matches(change.next().orElseThrow());
  }

  /**
   * Under the writer lock, so no anchored write is between its commit and its records: reads the row again outside the
   * caller's transaction. The caller's read is served only when that committed row is accepted and the caller saw either
   * the same state or one a write replaced moments ago, which means its snapshot predates that commit. Anything else,
   * including a row put back and then restored before this read, is a mismatch.
   */
  private Optional<Mismatch> recheck(UUID user, UUID id, Seen seen) {
    lockForRead();
    try {
      faults.before(Step.RECHECK);
      Optional<VaultAnchorRow> fresh = freshRow(id).filter(row -> row.userId().equals(user));
      AnchorItemState now = fresh.map(VaultAnchorRow::state).orElse(null);
      AnchorItemState anchored = anchoredNow(user, id);
      if (!accepts(user, id, now == null ? null : Seen.of(now)))
        return Optional.of(kind(anchored, now == null ? null : now.generation()));
      if (sameState(seen, now) || replacedRecently(id, seen))
        return Optional.empty();
      return Optional.of(kind(anchored, seen == null ? null : seen.generation()));
    } finally {
      writer.unlock();
    }
  }

  /** The state the anchor holds for the item now: a known unrecorded commit first, else the anchored item. */
  private AnchorItemState anchoredNow(UUID user, UUID id) {
    AnchorChange known = committedUnrecorded.getOrDefault(user, Map.of()).get(id);
    if (known != null)
      return known.next().orElse(null);
    AnchorState state = states.get(user);
    return state == null ? null : state.item(id).orElse(null);
  }

  private static boolean sameState(Seen seen, AnchorItemState state) {
    return seen == null ? state == null : state != null && seen.matches(state);
  }

  /** Whether {@code seen} is a state a write replaced within {@link #SUPERSEDED_KEEP}. Holds {@link #writer}. */
  private boolean replacedRecently(UUID id, Seen seen) {
    long oldest = System.nanoTime() - SUPERSEDED_KEEP.toNanos();
    for (Superseded replaced : superseded.getOrDefault(id, List.of()))
      if (replaced.at() - oldest >= 0 && sameState(seen, replaced.state()))
        return true;
    return false;
  }

  /** A write is about to replace {@code previous} ({@code null}: no row): keep it briefly for older reads. Holds the lock. */
  private void supersede(UUID id, AnchorItemState previous) {
    long now = System.nanoTime();
    long oldest = now - SUPERSEDED_KEEP.toNanos();
    superseded.entrySet().removeIf(entry -> entry.getValue().get(entry.getValue().size() - 1).at() - oldest < 0);
    List<Superseded> kept = new ArrayList<>(superseded.getOrDefault(id, List.of()));
    kept.removeIf(replaced -> replaced.at() - oldest < 0);
    kept.add(new Superseded(previous, now));
    while (kept.size() > SUPERSEDED_MAX)
      kept.remove(0);
    superseded.put(id, List.copyOf(kept));
  }

  private void lockForRead() {
    try {
      if (!writer.tryLock(lockWait.toNanos(), TimeUnit.NANOSECONDS))
        throw VaultAnchorUnavailable.read(null);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw VaultAnchorUnavailable.read(null);
    }
  }

  /**
   * The committed row as it is now, on a connection of its own outside any Spring transaction, so the caller's
   * transaction and its persistence context are left alone.
   */
  private Optional<VaultAnchorRow> freshRow(UUID id) {
    DataSource source = jdbc.getDataSource();
    if (source == null)
      throw VaultAnchorUnavailable.read(null);
    try (Connection connection = source.getConnection()) {
      try (PreparedStatement select = connection.prepareStatement(FRESH_ROW)) {
        select.setObject(1, id);
        try (ResultSet result = select.executeQuery()) {
          return result.next() ? Optional.of(VaultAnchorRow.read(result)) : Optional.empty();
        }
      } finally {
        if (!connection.getAutoCommit())
          connection.rollback();
      }
    } catch (SQLException | RuntimeException failure) {
      log.warn("Vault read refused: the rollback anchor could not read the row again ({})",
        failure.getClass().getSimpleName());
      throw VaultAnchorUnavailable.read(failure);
    }
  }

  private void report(UUID id, Mismatch kind) {
    if (reported.add(id + "/" + kind))
      events.recordAnchorMismatch(id, kind.label());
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

  /**
   * ADR-0025 §2, compaction: replaces each log that has grown past {@code minRecords} records since its snapshot with one
   * snapshot of the anchor this process holds, continuing its numbering. Takes {@link #writer} one user at a time, so
   * vault writes pause only briefly; a user whose lock stays taken for the whole wait is left for the next run. The
   * snapshot records the commits whose {@code commit} append failed and keeps every pending record. A log that cannot be
   * read again, or whose known commits do not fit it, is left as it is: the next write or start deals with it. The
   * caller keeps keyring rotation and migration jobs out (ADR-0026 §3). Nothing about users or items is logged.
   */
  public Compaction compact(long minRecords) {
    int[] counts = rewriteEach(state -> state.recordsSinceSnapshot() >= minRecords, "compaction");
    return new Compaction(counts[0], counts[1], counts[2], counts[3]);
  }

  /**
   * ADR-0026 §3 step 3: after a master key rotation, replaces each log that names another master key than the active one
   * with one snapshot of the anchor this process holds, under the active key, as {@link #compact} does. The keyring
   * calls it while it holds its job lock, once the rotated keyring is in use; a log left here keeps the key it names in
   * use, and the next rotation or start re-signs it.
   */
  @Override
  public AnchorLog.Resigned resign() {
    if (logs == null)
      return new AnchorLog.Resigned(0, 0);
    String active = logs.activeKeyId();
    int[] counts = rewriteEach(state -> !active.equals(state.masterKeyId()), "re-signing");
    return new AnchorLog.Resigned(counts[0], counts[2] + counts[3]);
  }

  /**
   * ADR-0026 §3 step 4: the master keys the logs name, read under {@link #writer} so that no write appends to a log while
   * it is read. Writes pause for the read. Throws when the lock stays taken, as a log that cannot be read does, so the
   * keyring keeps every key in use until a later start or rotation.
   */
  @Override
  public Map<UUID, String> namedKeys() {
    if (logs == null)
      return Map.of();
    boolean locked;
    try {
      locked = writer.tryLock(lockWait.toNanos(), TimeUnit.NANOSECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      locked = false;
    }
    if (!locked)
      throw new IllegalStateException("rollback anchor busy: vault writes kept the anchor logs locked");
    try {
      return logs.namedKeys();
    } finally {
      writer.unlock();
    }
  }

  /**
   * Rewrites, one user at a time under {@link #writer}, each log whose state {@code due} accepts. Returns rewritten,
   * not due, busy and failed counts.
   */
  private int[] rewriteEach(Predicate<AnchorState> due, String what) {
    int[] counts = new int[4];
    if (logs == null)
      return counts;
    for (UUID user : new TreeSet<>(states.keySet())) {
      boolean locked;
      try {
        locked = writer.tryLock(lockWait.toNanos(), TimeUnit.NANOSECONDS);
      } catch (InterruptedException interrupted) {
        // Keep the interrupt: every later user is skipped the same way.
        Thread.currentThread().interrupt();
        locked = false;
      }
      if (!locked) {
        counts[2]++;
        continue;
      }
      try {
        AnchorState state = states.get(user);
        if (state.broken() || reload.contains(user)) {
          state = logs.load(user).orElseThrow(() -> new AnchorLogException(AnchorLogException.Reason.UNWRITABLE));
          states.put(user, state);
          reload.remove(user);
        }
        if (!due.test(state)) {
          counts[1]++;
          continue;
        }
        faults.before(Step.COMPACT);
        AnchorState rewritten = logs.rewrite(state, committedUnrecorded.getOrDefault(user, Map.of()));
        states.put(user, rewritten);
        committedUnrecorded.remove(user);
        counts[0]++;
      } catch (RuntimeException failure) {
        // A rewrite that failed marked the state broken, so the user's next write reads the log again.
        counts[3]++;
        log.warn("Rollback anchor {} left a log as it was ({})", what, reason(failure));
      } finally {
        writer.unlock();
      }
    }
    return counts;
  }

  /** What one compaction run did, in numbers of user logs; {@code busy} includes users left after an interrupt. */
  public record Compaction(int compacted, int belowThreshold, int busy, int failed) {
  }

  /** Test seam: runs before each append of the write order, which a test can make fail. */
  @FunctionalInterface
  interface Faults {
    void before(Step step);
  }

  enum Step {
    PENDING, COMMIT, ABORT, RECHECK, COMPACT
  }

  /** How a row differs from its owner's anchor (ADR-0025): the names security events and startup use. */
  public enum Mismatch {
    /** The row's generation is lower than the anchored one: an older copy was put back. */
    OLDER(1),
    /** The row's generation is higher than the anchored one: written past the anchor. */
    NEWER(2),
    /** Same generation, but the envelope or the details differ. */
    CHANGED(3),
    /** A row the anchor does not hold. */
    UNKNOWN(4),
    /** An anchored item whose row is gone. */
    MISSING(5);

    private final int code;

    Mismatch(int code) {
      this.code = code;
    }

    String label() {
      return name().toLowerCase(Locale.ROOT);
    }

    /** The fixed byte a confirmation code's input carries for this kind (ADR-0025 §4). */
    int code() {
      return code;
    }
  }

  /** What a read saw of a row: its whole state, or, from a list projection, its generation and details digest only. */
  private static final class Seen {

    private final AnchorItemState whole;
    private final long generation;
    private final byte[] detailsDigest;

    private Seen(AnchorItemState whole, long generation, byte[] detailsDigest) {
      this.whole = whole;
      this.generation = generation;
      this.detailsDigest = detailsDigest;
    }

    static Seen of(AnchorItemState state) {
      return new Seen(state, state.generation(), null);
    }

    static Seen listed(long generation, byte[] detailsDigest) {
      return new Seen(null, generation, detailsDigest.clone());
    }

    long generation() {
      return generation;
    }

    boolean matches(AnchorItemState anchored) {
      if (whole != null)
        return whole.equals(anchored);
      return generation == anchored.generation() && MessageDigest.isEqual(detailsDigest, anchored.detailsDigest());
    }
  }

  /** A state a write replaced, and when ({@link System#nanoTime}). */
  private record Superseded(AnchorItemState state, long at) {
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
      Map<UUID, AnchorItemState> previous = new HashMap<>();
      for (UUID id : ids)
        previous.put(id, state.item(id).orElse(null));
      logs.append(state, records);
      previous.forEach(VaultAnchor.this::supersede);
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
          committedUnrecorded.merge(user.getKey(), Map.copyOf(intended.get(user.getKey())), (known, added) -> {
            Map<UUID, AnchorChange> merged = new HashMap<>(known);
            merged.putAll(added);
            return Map.copyOf(merged);
          });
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
