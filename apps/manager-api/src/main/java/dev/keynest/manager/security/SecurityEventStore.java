package dev.keynest.manager.security;

import jakarta.annotation.PreDestroy;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * ADR-0027 §7: writes security events to {@code security_events}, never in the way of a request. A request only puts
 * its event on a bounded queue; one background thread writes the queue in batches, each batch in one transaction,
 * about once a second. When the queue is full or a batch fails, its events are dropped and counted, and a warning is
 * logged at most once a minute. The log line is written either way, so it stays the complete copy.
 *
 * <p>The row's account comes from the {@code users} table at write time, so an account deleted before its events are
 * written leaves them without an account; the daily retention run removes the account ID of events whose account was
 * deleted later.
 */
@Component
@DependsOnDatabaseInitialization
public final class SecurityEventStore {
  static final int CAPACITY = 10_000;
  static final int BATCH = 500;
  static final Duration FLUSH_INTERVAL = Duration.ofSeconds(1);
  static final Duration WARNING_INTERVAL = Duration.ofMinutes(1);
  private static final int QUERY_TIMEOUT_SECONDS = 10;
  private static final Logger LOG = LoggerFactory.getLogger(SecurityEventStore.class);
  private static final String INSERT = """
    INSERT INTO security_events (event_id, schema_version, occurred_at, action, outcome, http_status, account_id,
      item_id, mismatch, counts, result, run_token_id, agent_connection_id, agent_tool,
      agent_run_id)
    VALUES (?, 1, ?, ?, ?, ?, (SELECT id FROM users WHERE id = ?), ?, ?, ?, ?, ?,
      (SELECT id FROM agent_connections WHERE id = ?), ?, ?)
    """;
  private static final String DELETE_OLDER = """
    DELETE FROM security_events WHERE event_id IN (
      SELECT event_id FROM security_events
      WHERE occurred_at < CURRENT_TIMESTAMP - (CAST(? AS BIGINT) * INTERVAL '1' SECOND)
      FETCH FIRST ? ROWS ONLY)
    """;
  // No foreign key: its check would lock owner rows that sign-in and password changes lock too.
  private static final String FORGET_DELETED_ACCOUNTS = """
    UPDATE security_events SET account_id = NULL, agent_connection_id = NULL, agent_run_id = NULL
    WHERE account_id IS NOT NULL AND NOT EXISTS (SELECT 1 FROM users WHERE users.id = security_events.account_id)
    """;

  private final JdbcTemplate jdbc;
  private final TransactionTemplate transactions;
  private final BlockingQueue<SecurityEvent> queue;
  private final LongSupplier nanoTime;
  private final AtomicLong dropped = new AtomicLong();
  private final AtomicLong droppedSinceWarning = new AtomicLong();
  private final AtomicLong lastWarning;
  private final ScheduledExecutorService writer;
  private volatile boolean closed;

  @Autowired
  public SecurityEventStore(DataSource source) {
    this(source, CAPACITY, System::nanoTime, true);
  }

  SecurityEventStore(DataSource source, int capacity, LongSupplier nanoTime, boolean start) {
    // Its own template with a timeout: a hung database must not hold the writer for long.
    jdbc = new JdbcTemplate(Objects.requireNonNull(source, "data source"));
    jdbc.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
    transactions = new TransactionTemplate(new DataSourceTransactionManager(source));
    queue = new ArrayBlockingQueue<>(capacity);
    this.nanoTime = nanoTime;
    lastWarning = new AtomicLong(nanoTime.getAsLong() - WARNING_INTERVAL.toNanos());
    if (!start) {
      writer = null;
      return;
    }
    writer = Executors.newSingleThreadScheduledExecutor(task -> {
      Thread thread = new Thread(task, "keynest-security-events");
      thread.setDaemon(true);
      return thread;
    });
    long every = FLUSH_INTERVAL.toMillis();
    writer.scheduleWithFixedDelay(this::flushQuietly, every, every, TimeUnit.MILLISECONDS);
  }

  /** Queues one event for writing. Never blocks and never throws: a full queue drops the event and counts it. */
  public void offer(SecurityEvent event) {
    if (closed || !queue.offer(event))
      drop(1);
  }

  /** Counts an event whose fields did not pass the fixed-field checks, so it was never queued. */
  void dropInvalid() {
    drop(1);
  }

  /** Every event dropped since this store started, because the queue was full or a batch could not be written. */
  public long dropped() {
    return dropped.get();
  }

  /**
   * Writes what is queued now, in batches, on the calling thread. Returns the number of events written. When a batch
   * fails, everything still queued is dropped and counted rather than retried, so a database that is down or slow costs
   * one batch's wait, not one per batch.
   */
  public synchronized int flush() {
    int written = 0;
    List<SecurityEvent> batch = new ArrayList<>(BATCH);
    while (queue.drainTo(batch, BATCH) > 0) {
      try {
        transactions
          .executeWithoutResult(status -> jdbc.batchUpdate(INSERT, batch, batch.size(), SecurityEventStore::bind));
        written += batch.size();
      } catch (RuntimeException failure) {
        // Never log the exception: it may carry statements or connection details.
        drop(batch.size() + dropQueued());
        break;
      } finally {
        batch.clear();
      }
    }
    return written;
  }

  /**
   * ADR-0043 §6: writes one event at once, in the caller's transaction, and lets a failure reach the caller. Only for the
   * run token events, whose step must not happen without its record.
   */
  void writeNow(SecurityEvent event) {
    if (jdbc.update(INSERT, insert -> bind(insert, event)) != 1)
      throw new IllegalStateException("security event not stored");
  }

  private static void bind(PreparedStatement insert, SecurityEvent event) throws SQLException {
    insert.setObject(1, event.eventId());
    insert.setObject(2, OffsetDateTime.ofInstant(event.occurredAt(), ZoneOffset.UTC));
    insert.setString(3, event.action().name());
    insert.setString(4, event.outcome().name());
    insert.setInt(5, event.httpStatus());
    insert.setObject(6, event.accountId());
    insert.setObject(7, event.itemId());
    insert.setString(8, event.mismatch());
    insert.setString(9, event.countsText());
    insert.setString(10, event.result());
    insert.setObject(11, event.runTokenId());
    insert.setObject(12, event.agentConnection());
    insert.setString(13, event.agentTool());
    insert.setObject(14, event.agentRun());
  }

  private int dropQueued() {
    List<SecurityEvent> rest = new ArrayList<>();
    queue.drainTo(rest);
    return rest.size();
  }

  private void flushQuietly() {
    try {
      flush();
    } catch (RuntimeException unexpected) {
      // flush counts every failed batch itself; this only keeps the periodic writer alive.
      LOG.warn("Security event writer failed ({}); the next run will retry.", unexpected.getClass().getSimpleName());
    }
  }

  /**
   * Deletes events older than {@code retention} by comparing their time with database time, {@code batchSize} rows at a
   * time, until a batch deletes fewer or {@code batches} batches ran. Then removes the account ID from events whose
   * account no longer exists. Safe to repeat. Returns the number of rows deleted.
   */
  int deleteOlderThan(Duration retention, int batches, int batchSize) {
    long seconds = retention.toSeconds();
    int deleted = 0;
    for (int run = 0; run < batches; run++) {
      int rows = jdbc.update(DELETE_OLDER, seconds, batchSize);
      deleted += rows;
      if (rows < batchSize)
        break;
    }
    jdbc.update(FORGET_DELETED_ACCOUNTS);
    return deleted;
  }

  private void drop(int events) {
    if (events == 0)
      return;
    dropped.addAndGet(events);
    droppedSinceWarning.addAndGet(events);
    long now = nanoTime.getAsLong();
    long last = lastWarning.get();
    if (now - last >= WARNING_INTERVAL.toNanos() && lastWarning.compareAndSet(last, now)) {
      long reported = droppedSinceWarning.getAndSet(0);
      LOG.warn("Security events not stored: {} dropped since the last warning (queue full, database unavailable or"
        + " invalid fields); their log lines were written.", reported);
    }
  }

  /**
   * Stops the writer and writes what is still queued, so a clean stop keeps its last events. When the writer does not
   * stop in time (the database is slow), what is still queued is dropped and counted instead, so shutdown is not held.
   */
  @PreDestroy
  public void close() {
    closed = true;
    boolean stopped = true;
    if (writer != null) {
      writer.shutdown();
      try {
        stopped = writer.awaitTermination(QUERY_TIMEOUT_SECONDS, TimeUnit.SECONDS);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        stopped = false;
      }
    }
    if (!stopped) {
      drop(dropQueued());
      return;
    }
    try {
      flush();
    } catch (RuntimeException unexpected) {
      LOG.warn("Security events still queued at shutdown could not be written ({}).",
        unexpected.getClass().getSimpleName());
    }
  }
}
