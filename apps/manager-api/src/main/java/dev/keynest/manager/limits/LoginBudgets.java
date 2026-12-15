package dev.keynest.manager.limits;

import dev.keynest.manager.config.LoginThrottleProperties;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.locks.ReentrantLock;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * ADR-0027 §3: sign-in budgets and known clients shared by every API instance through {@code login_budgets} and
 * {@code login_known_clients}.
 *
 * <p>Each row counts verified failures in its window and, apart from them, the admitted attempts that have no verdict
 * yet ({@code pending}). An attempt is admitted only while {@code failures + pending} is below the limit, and is added to
 * {@code pending} in the same transaction that checks it, so instances together never have more attempts in flight or
 * failed than the limit. A verdict takes the attempt out of {@code pending}; a failure then adds to {@code failures},
 * and the cooldown starts when verified failures reach the limit, so attempts still in flight never start it. A pair
 * budget (identity and client bucket) applies to every client; the identity budget, and its cooldown, refuse only
 * clients that are not known for the identity. A known client's attempt is not held on the identity, but its failure
 * is counted there after verification, as before. Rows are locked in one order (pair, then identity), and cleanup skips
 * rows that are locked, so two transactions never wait on each other in a cycle. Times are the database's.
 *
 * <p>Each table holds at most its configured bound per installation (per kind for the budgets), judged by a row count
 * that this instance keeps up to date with its own inserts and deletes and that is refreshed from the database every
 * ten seconds. A missing budget row while the table is full refuses an unknown client after one prune of finished
 * rows; a known client is still admitted. A full known-client table stops adding markers but never refuses a sign-in.
 * Callers turn a database failure into a refusal; nothing here lets an attempt through uncounted on failure.
 */
@Component
public final class LoginBudgets {
  /** Which budget a row is. */
  public enum Kind {
    PAIR(1), IDENTITY(2);

    final int code;

    Kind(int code) {
      this.code = code;
    }
  }

  /** The outcome of an admission. */
  public sealed interface Admission permits Admitted, Refused, Full {
  }

  /** Admitted; {@code counted} lists the budgets this attempt was counted in. */
  public record Admitted(List<Counted> counted) implements Admission {
    public Admitted {
      counted = List.copyOf(counted);
    }
  }

  /** Refused; retry after {@code retrySeconds} (at least 1). */
  public record Refused(long retrySeconds) implements Admission {
  }

  /** Refused because a budget table is full and holds no row for this attempt. */
  public record Full() implements Admission {
  }

  /** One budget an attempt was counted in, with the window it was counted in. */
  public record Counted(Kind kind, byte[] key, OffsetDateTime windowUntil) {
    public Counted {
      key = key.clone();
    }

    @Override
    public byte[] key() {
      return key.clone();
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof Counted that && kind == that.kind && Arrays.equals(key, that.key)
        && windowUntil.isEqual(that.windowUntil);
    }

    @Override
    public int hashCode() {
      return 31 * kind.hashCode() + Arrays.hashCode(key);
    }

    @Override
    public String toString() {
      return "Counted[" + kind + "]";
    }
  }

  /** How an attempt ended. */
  public enum Verdict {
    /** The password matched. */
    SUCCEEDED,
    /** The password did not match, or the account cannot sign in. */
    FAILED,
    /** No verdict, for example a busy verifier or a failed write. */
    ABORTED
  }

  /** The most known-client markers kept for one identity; the oldest is replaced. */
  public static final int MAX_MARKERS_PER_IDENTITY = 8;
  static final Duration REFRESH_INTERVAL = Duration.ofSeconds(10);
  static final int CLEANUP_BATCH = 1000;

  private static final String INSERT_BUDGET = "INSERT INTO login_budgets (budget_key, kind, failures, pending, "
    + "window_until) VALUES (?, ?, 0, 0, ?) ON CONFLICT DO NOTHING";
  private static final String LOCK_BUDGET = "SELECT failures, pending, window_until, cooldown_until FROM login_budgets "
    + "WHERE budget_key = ? FOR UPDATE";
  private static final String UPDATE_BUDGET = "UPDATE login_budgets SET failures = ?, pending = ?, window_until = ?, "
    + "cooldown_until = ? WHERE budget_key = ?";
  private static final String DELETE_BUDGET = "DELETE FROM login_budgets WHERE budget_key = ?";
  // Finished rows: nothing counted in an open window and no cooldown, an ended window and no cooldown, or a cooldown
  // that has ended. The outer condition repeats the inner one, so PostgreSQL re-checks it on the row it locks. On
  // PostgreSQL the inner select skips rows that an admission holds, so cleanup never waits on one in a cycle.
  private static final String FINISHED_BUDGET = "(cooldown_until IS NULL AND ((failures = 0 AND pending = 0) OR "
    + "window_until <= CURRENT_TIMESTAMP)) OR cooldown_until <= CURRENT_TIMESTAMP";
  private static final String DELETE_FINISHED_BUDGETS = "DELETE FROM login_budgets WHERE (" + FINISHED_BUDGET
    + ") AND budget_key IN (SELECT budget_key FROM login_budgets WHERE " + FINISHED_BUDGET + " LIMIT ?";
  private static final String KNOWN_UNTIL = "CURRENT_TIMESTAMP + (CAST(? AS BIGINT) * INTERVAL '1' SECOND)";
  private static final String DELETE_EXPIRED_KNOWN = "DELETE FROM login_known_clients WHERE known_until <= "
    + "CURRENT_TIMESTAMP AND pair_key IN (SELECT pair_key FROM login_known_clients WHERE known_until <= "
    + "CURRENT_TIMESTAMP LIMIT ?";
  private static final String SKIP_LOCKED = " FOR UPDATE SKIP LOCKED)";

  private final LimiterPool pool;
  private final LoginThrottleProperties properties;
  private final Duration pruneSpacing;
  private final AtomicLongArray budgetRows = new AtomicLongArray(Kind.values().length);
  private final AtomicLong knownRows = new AtomicLong();
  private volatile long lastRefreshNanos = System.nanoTime() - REFRESH_INTERVAL.toNanos();
  private final ReentrantLock refreshLock = new ReentrantLock();
  private final ReentrantLock pruneLock = new ReentrantLock();
  private final ReentrantLock pruneKnownLock = new ReentrantLock();
  private long lastPruneNanos;
  private boolean pruned;
  private long lastKnownPruneNanos;
  private boolean knownPruned;

  @Autowired
  public LoginBudgets(LimiterPool pool, LoginThrottleProperties properties) {
    this(pool, properties, Duration.ofSeconds(1));
  }

  LoginBudgets(LimiterPool pool, LoginThrottleProperties properties, Duration pruneSpacing) {
    this.pool = Objects.requireNonNull(pool, "pool");
    this.properties = Objects.requireNonNull(properties, "properties");
    this.pruneSpacing = Objects.requireNonNull(pruneSpacing, "pruneSpacing");
  }

  /**
   * Checks and counts one attempt against its pair budget and its identity budget. A full table with no row for the
   * attempt prunes finished rows once and tries again.
   */
  public Admission admit(byte[] pairKey, byte[] identityKey, boolean known) {
    refreshIfStale();
    Admission admission = admitOnce(pairKey, identityKey, known);
    if (admission instanceof Full && roomAfterPrune())
      admission = admitOnce(pairKey, identityKey, known);
    return admission;
  }

  /**
   * Ends an attempt: takes it out of {@code pending} if its window is still the row's, counts a failure, and starts a
   * cooldown when verified failures reach the limit. A success also clears its pair's failures and cooldown; it never
   * clears the identity's.
   */
  public void complete(byte[] pairKey, byte[] identityKey, List<Counted> counted, Verdict verdict) {
    Objects.requireNonNull(verdict, "verdict");
    int[] change = new int[Kind.values().length];
    pool.inTransaction(jdbc -> {
      OffsetDateTime now = now(jdbc);
      for (Kind kind : Kind.values())
        change[kind.ordinal()] = end(jdbc, kind, kind == Kind.PAIR ? pairKey : identityKey, find(counted, kind),
          verdict, now);
      return null;
    });
    for (Kind kind : Kind.values())
      budgetRows.addAndGet(kind.ordinal(), change[kind.ordinal()]);
  }

  /** Ends one budget's share of an attempt; returns the change in that table's row count. */
  private int end(JdbcTemplate jdbc, Kind kind, byte[] key, Counted mine, Verdict verdict, OffsetDateTime now) {
    Row row = lock(jdbc, key);
    int change = 0;
    Counted held = mine;
    if (row == null) {
      if (verdict != Verdict.FAILED)
        return 0;
      // The row was removed (its window ended, or cleanup took it); the failure is counted in a new one.
      if (jdbc.update(INSERT_BUDGET, key, kind.code, now.plusSeconds(properties.getWindowSeconds())) > 0)
        change = 1;
      row = lock(jdbc, key);
      if (row == null)
        return change;
      held = null;
    }
    if (held != null && row.windowUntil.isEqual(held.windowUntil()))
      row.pending = Math.max(0, row.pending - 1);
    if (verdict == Verdict.SUCCEEDED && kind == Kind.PAIR) {
      row.failures = 0;
      row.cooldownUntil = null;
    } else if (verdict == Verdict.FAILED) {
      row.normalize(now, Duration.ofSeconds(properties.getWindowSeconds()));
      if (row.cooldownUntil == null) {
        row.failures++;
        if (row.failures >= properties.getFailureLimit())
          row.cooldownUntil = now.plusSeconds(properties.getCooldownSeconds());
      }
    }
    if (row.failures == 0 && row.pending == 0 && row.cooldownUntil == null) {
      if (delete(jdbc, key))
        change--;
    } else
      write(jdbc, key, row);
    return change;
  }

  /** Whether {@code pairKey}'s client is known for its identity. */
  public boolean known(byte[] pairKey) {
    Long rows = pool.jdbc().queryForObject(
      "SELECT COUNT(*) FROM login_known_clients WHERE pair_key = ? AND known_until > CURRENT_TIMESTAMP", Long.class,
      pairKey);
    return rows != null && rows > 0;
  }

  /**
   * Marks {@code pairKey}'s client as known for its identity for the configured lifetime. An identity keeps at most
   * {@value #MAX_MARKERS_PER_IDENTITY} markers, its oldest replaced first; a full table adds no new marker.
   */
  public void remember(byte[] identityKey, byte[] pairKey) {
    long ttl = properties.getKnownClientTtlSeconds();
    if (ttl == 0)
      return;
    JdbcTemplate jdbc = pool.jdbc();
    if (jdbc.update("UPDATE login_known_clients SET known_until = " + KNOWN_UNTIL + " WHERE pair_key = ?", ttl,
      pairKey) > 0)
      return;
    Long markers = jdbc.queryForObject("SELECT COUNT(*) FROM login_known_clients WHERE identity_key = ?", Long.class,
      identityKey);
    if (markers != null && markers >= MAX_MARKERS_PER_IDENTITY) {
      // Replacing this identity's oldest marker keeps the table's size, so it is allowed when the table is full.
      knownRows.addAndGet(-jdbc.update("DELETE FROM login_known_clients WHERE pair_key IN (SELECT pair_key FROM "
        + "login_known_clients WHERE identity_key = ? ORDER BY known_until, marker LIMIT 1)", identityKey));
    } else if (knownRows.get() >= properties.getMaxKnownClients() && !knownRoomAfterPrune())
      return;
    knownRows
      .addAndGet(jdbc.update("INSERT INTO login_known_clients (pair_key, identity_key, known_until) VALUES (?, ?, "
        + KNOWN_UNTIL + ") ON CONFLICT DO NOTHING", pairKey, identityKey, ttl));
    // Two instances adding markers at once can pass the cap; keep only the newest.
    knownRows.addAndGet(-jdbc.update("DELETE FROM login_known_clients WHERE identity_key = ? AND pair_key NOT IN "
      + "(SELECT pair_key FROM login_known_clients WHERE identity_key = ? ORDER BY known_until DESC, marker DESC "
      + "LIMIT ?)", identityKey, identityKey, MAX_MARKERS_PER_IDENTITY));
  }

  /** Refreshes the row counts that decide whether the tables are full. Each instance calls this every ten seconds. */
  public void refreshCounts() {
    JdbcTemplate jdbc = pool.jdbc();
    for (Kind kind : Kind.values()) {
      Long rows = jdbc.queryForObject("SELECT COUNT(*) FROM login_budgets WHERE kind = ?", Long.class, kind.code);
      budgetRows.set(kind.ordinal(), rows == null ? 0 : rows);
    }
    Long known = jdbc.queryForObject("SELECT COUNT(*) FROM login_known_clients", Long.class);
    knownRows.set(known == null ? 0 : known);
    lastRefreshNanos = System.nanoTime();
  }

  /** Removes up to {@code batches} batches each of finished budgets and expired markers; returns the rows removed. */
  public int removeExpired(int batches) {
    JdbcTemplate jdbc = pool.jdbc();
    int removed = 0;
    for (String sql : List.of(finishedBudgets(), expiredKnown())) {
      for (int batch = 0; batch < batches; batch++) {
        int changed = jdbc.update(sql, CLEANUP_BATCH);
        removed += changed;
        if (changed < CLEANUP_BATCH)
          break;
      }
    }
    return removed;
  }

  private Admission admitOnce(byte[] pairKey, byte[] identityKey, boolean known) {
    long limit = properties.getFailureLimit();
    boolean[] inserted = new boolean[Kind.values().length];
    Admission admission = pool.inTransaction(jdbc -> {
      OffsetDateTime now = now(jdbc);
      Duration window = Duration.ofSeconds(properties.getWindowSeconds());
      Row pair = insertAndLock(jdbc, Kind.PAIR, pairKey, known, now, window, inserted);
      if (pair == null)
        return rollback(new Full());
      pair.normalize(now, window);
      if (pair.cooldownUntil != null)
        return rollback(new Refused(seconds(now, pair.cooldownUntil)));
      if (pair.failures + pair.pending >= limit)
        return rollback(new Refused(1));
      List<Counted> counted = new ArrayList<>(2);
      // A known client is not held on the identity: its pair bounds it, and its failure is counted there later.
      if (!known) {
        Row identity = insertAndLock(jdbc, Kind.IDENTITY, identityKey, false, now, window, inserted);
        if (identity == null)
          return rollback(new Full());
        identity.normalize(now, window);
        if (identity.cooldownUntil != null)
          return rollback(new Refused(seconds(now, identity.cooldownUntil)));
        if (identity.failures + identity.pending >= limit)
          return rollback(new Refused(1));
        identity.pending++;
        write(jdbc, identityKey, identity);
        counted.add(new Counted(Kind.IDENTITY, identityKey, identity.windowUntil));
      }
      pair.pending++;
      write(jdbc, pairKey, pair);
      counted.add(0, new Counted(Kind.PAIR, pairKey, pair.windowUntil));
      return new Admitted(counted);
    });
    if (admission instanceof Admitted)
      for (Kind kind : Kind.values())
        if (inserted[kind.ordinal()])
          budgetRows.incrementAndGet(kind.ordinal());
    return admission;
  }

  /** Inserts a missing row unless its table is full and the client is unknown, then locks it; null when absent. */
  private Row insertAndLock(JdbcTemplate jdbc, Kind kind, byte[] key, boolean known, OffsetDateTime now,
    Duration window, boolean[] inserted) {
    Row row = lock(jdbc, key);
    if (row != null)
      return row;
    // A known client is admitted when the table is full; its rows are bounded by the marker table.
    if (!known && budgetRows.get(kind.ordinal()) >= properties.getMaxEntries())
      return null;
    if (jdbc.update(INSERT_BUDGET, key, kind.code, now.plus(window)) > 0)
      inserted[kind.ordinal()] = true;
    return lock(jdbc, key);
  }

  private static Row lock(JdbcTemplate jdbc, byte[] key) {
    List<Row> rows = jdbc.query(LOCK_BUDGET, (rs, n) -> new Row(rs.getInt(1), rs.getInt(2),
      rs.getObject(3, OffsetDateTime.class), rs.getObject(4, OffsetDateTime.class)), key);
    return rows.isEmpty() ? null : rows.get(0);
  }

  private static void write(JdbcTemplate jdbc, byte[] key, Row row) {
    jdbc.update(UPDATE_BUDGET, row.failures, row.pending, row.windowUntil, row.cooldownUntil, key);
  }

  private static boolean delete(JdbcTemplate jdbc, byte[] key) {
    return jdbc.update(DELETE_BUDGET, key) > 0;
  }

  private boolean roomAfterPrune() {
    if (!pruneLock.tryLock())
      return false;
    try {
      long now = System.nanoTime();
      if (pruned && now - lastPruneNanos < pruneSpacing.toNanos())
        return false;
      pruned = true;
      lastPruneNanos = now;
      pool.jdbc().update(finishedBudgets(), CLEANUP_BATCH);
      refreshCounts();
      return true;
    } finally {
      pruneLock.unlock();
    }
  }

  private boolean knownRoomAfterPrune() {
    if (!pruneKnownLock.tryLock())
      return false;
    try {
      long now = System.nanoTime();
      if (!knownPruned || now - lastKnownPruneNanos >= pruneSpacing.toNanos()) {
        knownPruned = true;
        lastKnownPruneNanos = now;
        pool.jdbc().update(expiredKnown(), CLEANUP_BATCH);
        refreshCounts();
      }
      return knownRows.get() < properties.getMaxKnownClients();
    } finally {
      pruneKnownLock.unlock();
    }
  }

  private String finishedBudgets() {
    return DELETE_FINISHED_BUDGETS + (pool.postgres() ? SKIP_LOCKED : ")");
  }

  private String expiredKnown() {
    return DELETE_EXPIRED_KNOWN + (pool.postgres() ? SKIP_LOCKED : ")");
  }

  private void refreshIfStale() {
    if (System.nanoTime() - lastRefreshNanos < REFRESH_INTERVAL.toNanos() || !refreshLock.tryLock())
      return;
    try {
      if (System.nanoTime() - lastRefreshNanos >= REFRESH_INTERVAL.toNanos())
        refreshCounts();
    } finally {
      refreshLock.unlock();
    }
  }

  private static OffsetDateTime now(JdbcTemplate jdbc) {
    return jdbc.queryForObject("SELECT CURRENT_TIMESTAMP", OffsetDateTime.class);
  }

  private static Counted find(List<Counted> counted, Kind kind) {
    for (Counted one : counted)
      if (one.kind() == kind)
        return one;
    return null;
  }

  private static <T> T rollback(T result) {
    LimiterPool.rollbackCurrent();
    return result;
  }

  private static long seconds(OffsetDateTime now, OffsetDateTime until) {
    long nanos = Duration.between(now, until).toNanos();
    return Math.max(1, (nanos + 999_999_999L) / 1_000_000_000L);
  }

  /** A budget row as read under its lock. */
  private static final class Row {
    int failures;
    int pending;
    OffsetDateTime windowUntil;
    OffsetDateTime cooldownUntil;

    Row(int failures, int pending, OffsetDateTime windowUntil, OffsetDateTime cooldownUntil) {
      this.failures = failures;
      this.pending = pending;
      this.windowUntil = windowUntil;
      this.cooldownUntil = cooldownUntil;
    }

    /**
     * Ends a cooldown or a window whose time is up, so the row starts over. Attempts held in the old window are
     * dropped from {@code pending}; their verdicts no longer match the row's window, so they take nothing back.
     */
    void normalize(OffsetDateTime now, Duration window) {
      boolean cooldownOver = cooldownUntil != null && !cooldownUntil.isAfter(now);
      boolean windowOver = cooldownUntil == null && !windowUntil.isAfter(now);
      if (cooldownOver || windowOver) {
        failures = 0;
        pending = 0;
        cooldownUntil = null;
        windowUntil = now.plus(window);
      }
    }
  }
}
