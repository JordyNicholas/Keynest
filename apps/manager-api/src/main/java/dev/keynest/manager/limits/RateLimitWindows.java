package dev.keynest.manager.limits;

import dev.keynest.manager.config.RateLimitProperties;
import dev.keynest.manager.keyring.LimitsKey;
import dev.keynest.manager.security.ClientBucket;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * ADR-0027 §2: fixed-window rate limits shared by every API instance through the {@code rate_limit_windows} table.
 *
 * <p>A request counts itself with one insert-or-update that returns the new count, so two instances cannot both see
 * room for the last request. A window starts at a key's first request and lasts the configured window; the next request
 * after it starts a new one. The key is a keyed digest of the route and the client bucket (IPv6 grouped by /64), never
 * the address.
 *
 * <p>The table holds at most {@code keynest.rate-limit.max-entries} rows per installation. A row count, refreshed every
 * ten seconds on each instance, says whether it is full: by a scheduled job, and by the first request after ten seconds
 * without a refresh, so a busy scheduler cannot leave it stale. While it is full, existing windows still count, and a
 * new key first removes expired windows (one request at a time, at most once a second; the others are refused at once
 * meanwhile); if the table is still full, the new key is refused. No unexpired window is ever removed. Because the count
 * is refreshed, the table can pass the bound by the new keys that arrive between two refreshes.
 *
 * <p>Statements commit on their own on {@link LimiterPool}, so {@code CURRENT_TIMESTAMP} is the statement's database
 * time on PostgreSQL and H2 (as for job leases, ADR-0027 §6). When the database or the pool cannot answer, the request
 * is refused as {@link Outcome#UNAVAILABLE}, never let through.
 */
@Component
public final class RateLimitWindows {
  /** What a request may do. */
  public enum Outcome {
    /** Within the limit. */
    ALLOWED,
    /** Over the limit of its window. */
    LIMITED,
    /** A new key while the table is full. */
    FULL,
    /** The database or the limiter pool could not answer. */
    UNAVAILABLE
  }

  static final String PURPOSE = "rate-limit";
  static final int CLEANUP_BATCH = 1000;
  static final Duration REFRESH_INTERVAL = Duration.ofSeconds(10);
  private static final Logger LOG = LoggerFactory.getLogger(RateLimitWindows.class);

  // Plain concatenation, not String.formatted: the statements are fixed text with JDBC parameters only.
  private static final String NEXT_HITS = "CASE WHEN w.window_until > CURRENT_TIMESTAMP "
    + "THEN LEAST(w.hits + 1, CAST(? AS INTEGER)) ELSE 1 END";
  private static final String NEXT_UNTIL = "CASE WHEN w.window_until > CURRENT_TIMESTAMP THEN w.window_until "
    + "ELSE CURRENT_TIMESTAMP + (CAST(? AS BIGINT) * INTERVAL '1' SECOND) END";
  private static final String NEW_UNTIL = "CURRENT_TIMESTAMP + (CAST(? AS BIGINT) * INTERVAL '1' SECOND)";

  private static final String POSTGRES_COUNT = "INSERT INTO rate_limit_windows AS w (window_key, hits, window_until) "
    + "VALUES (?, 1, " + NEW_UNTIL + ") ON CONFLICT (window_key) DO UPDATE SET hits = " + NEXT_HITS
    + ", window_until = " + NEXT_UNTIL + " RETURNING hits";
  private static final String H2_COUNT = "SELECT hits FROM FINAL TABLE (MERGE INTO rate_limit_windows w "
    + "USING (VALUES (CAST(? AS BYTEA))) AS r(k) ON w.window_key = r.k WHEN MATCHED THEN UPDATE SET hits = " + NEXT_HITS
    + ", window_until = " + NEXT_UNTIL
    + " WHEN NOT MATCHED THEN INSERT (window_key, hits, window_until) VALUES (r.k, 1, " + NEW_UNTIL + "))";
  private static final String POSTGRES_COUNT_EXISTING = "UPDATE rate_limit_windows AS w SET hits = " + NEXT_HITS
    + ", window_until = " + NEXT_UNTIL + " WHERE w.window_key = ? RETURNING hits";
  private static final String H2_COUNT_EXISTING = "SELECT hits FROM FINAL TABLE (UPDATE rate_limit_windows w SET hits = "
    + NEXT_HITS + ", window_until = " + NEXT_UNTIL + " WHERE w.window_key = ?)";
  private static final String DELETE_EXPIRED = """
    DELETE FROM rate_limit_windows WHERE window_until <= CURRENT_TIMESTAMP AND window_key IN (SELECT window_key
      FROM rate_limit_windows WHERE window_until <= CURRENT_TIMESTAMP ORDER BY window_until LIMIT ?)""";

  private final LimiterPool pool;
  private final LimitsKey limitsKey;
  private final RateLimitProperties properties;
  private final Duration pruneSpacing;
  private final ReentrantLock pruneLock = new ReentrantLock();
  private final ReentrantLock refreshLock = new ReentrantLock();
  private volatile boolean full;
  private volatile long lastRefreshNanos = System.nanoTime();
  private long lastPruneNanos;
  private boolean pruned;

  @Autowired
  public RateLimitWindows(LimiterPool pool, LimitsKey limitsKey, RateLimitProperties properties) {
    this(pool, limitsKey, properties, Duration.ofSeconds(1));
  }

  RateLimitWindows(LimiterPool pool, LimitsKey limitsKey, RateLimitProperties properties, Duration pruneSpacing) {
    this.pool = Objects.requireNonNull(pool, "pool");
    this.limitsKey = Objects.requireNonNull(limitsKey, "limitsKey");
    this.properties = Objects.requireNonNull(properties, "properties");
    this.pruneSpacing = Objects.requireNonNull(pruneSpacing, "pruneSpacing");
  }

  /** Counts one request on {@code route} from {@code resolvedClient} and says whether it may go on. */
  public Outcome hit(String route, String resolvedClient) {
    return hitKey(route, ClientBucket.of(resolvedClient));
  }

  /**
   * Counts one request on {@code route} from whatever {@code counted} names instead of a client, such as a run token's ID
   * (ADR-0043 §4). The table holds only a keyed digest of it.
   */
  public Outcome hitKey(String route, String counted) {
    Objects.requireNonNull(route, "route");
    Objects.requireNonNull(counted, "key");
    return hit(route + "\n" + counted, properties.getLimit(), properties.getWindowSeconds());
  }

  /**
   * Counts one request against a limit of its own (ADR-0044 §2), a minute long: {@code purpose} names the limit, and
   * {@code value} is what it counts, such as an account ID. Everything else is as for a route.
   */
  public Outcome hit(String purpose, String value, int limitPerMinute) {
    Objects.requireNonNull(purpose, "purpose");
    Objects.requireNonNull(value, "value");
    // A route starts with "/", so a purpose can never share a key with one.
    if (purpose.startsWith("/") || purpose.indexOf('\n') >= 0 || limitPerMinute < 1)
      throw new IllegalArgumentException("invalid limit");
    return hit(purpose + "\n" + value, limitPerMinute, 60);
  }

  private Outcome hit(String subject, int limit, long window) {
    try {
      byte[] key = limitsKey.digest(PURPOSE, subject);
      refreshIfStale();
      if (!full)
        return judge(count(key, limit, window), limit);
      Integer existing = countExisting(key, limit, window);
      if (existing != null)
        return judge(existing, limit);
      if (!roomAfterPrune())
        return Outcome.FULL;
      return judge(count(key, limit, window), limit);
    } catch (DataAccessException | IllegalStateException unavailable) {
      // Never log the exception: it may carry statements or connection details.
      LOG.warn("Rate limits unavailable; limited requests are refused until the database answers.");
      return Outcome.UNAVAILABLE;
    }
  }

  /** Refreshes whether the table is full. Each instance calls this every ten seconds. */
  public void refreshCount() {
    try {
      recount();
    } catch (DataAccessException | IllegalStateException unavailable) {
      LOG.warn("Rate limit table count unavailable; the next refresh will retry.");
    }
  }

  /** Removes up to {@code batches} batches of expired windows and returns how many rows went. */
  public int removeExpired(int batches) {
    int removed = 0;
    for (int batch = 0; batch < batches; batch++) {
      int changed = pool.jdbc().update(DELETE_EXPIRED, CLEANUP_BATCH);
      removed += changed;
      if (changed < CLEANUP_BATCH)
        break;
    }
    return removed;
  }

  private int count(byte[] key, int limit, long window) {
    JdbcTemplate jdbc = pool.jdbc();
    if (pool.postgres())
      return single(jdbc.queryForList(POSTGRES_COUNT, Integer.class, key, window, limit + 1, window));
    try {
      return single(jdbc.queryForList(H2_COUNT, Integer.class, key, limit + 1, window, window));
    } catch (DuplicateKeyException raced) {
      // H2's MERGE can lose an insert race to another request for the same new key; the row exists now.
      return single(jdbc.queryForList(H2_COUNT, Integer.class, key, limit + 1, window, window));
    }
  }

  private Integer countExisting(byte[] key, int limit, long window) {
    String sql = pool.postgres() ? POSTGRES_COUNT_EXISTING : H2_COUNT_EXISTING;
    List<Integer> hits = pool.jdbc().queryForList(sql, Integer.class, limit + 1, window, key);
    return hits.isEmpty() ? null : hits.get(0);
  }

  /**
   * Removes expired windows and recounts, at most once per spacing; says whether a new key fits now. While another
   * request is pruning, this one is refused at once instead of waiting behind it.
   */
  private boolean roomAfterPrune() {
    if (!pruneLock.tryLock())
      return false;
    try {
      long now = System.nanoTime();
      if (pruned && now - lastPruneNanos < pruneSpacing.toNanos())
        return !full;
      pruned = true;
      lastPruneNanos = now;
      removeExpired(1);
      recount();
      return !full;
    } finally {
      pruneLock.unlock();
    }
  }

  /** Recounts on the request path when no refresh has run for {@link #REFRESH_INTERVAL}; one request at a time. */
  private void refreshIfStale() {
    if (System.nanoTime() - lastRefreshNanos < REFRESH_INTERVAL.toNanos() || !refreshLock.tryLock())
      return;
    try {
      if (System.nanoTime() - lastRefreshNanos >= REFRESH_INTERVAL.toNanos())
        recount();
    } finally {
      refreshLock.unlock();
    }
  }

  private void recount() {
    Long rows = pool.jdbc().queryForObject("SELECT COUNT(*) FROM rate_limit_windows", Long.class);
    full = rows != null && rows >= properties.getMaxEntries();
    lastRefreshNanos = System.nanoTime();
  }

  private static int single(List<Integer> hits) {
    if (hits.size() != 1 || hits.get(0) == null)
      throw new IllegalStateException("rate limit count returned no row");
    return hits.get(0);
  }

  private static Outcome judge(int hits, int limit) {
    return hits <= limit ? Outcome.ALLOWED : Outcome.LIMITED;
  }
}
