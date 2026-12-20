package dev.keynest.manager.auth;

import dev.keynest.manager.config.BrowserSessionProperties;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * ADR-0033 §2: a browser session may reveal {@code limit} passwords in any {@link #WINDOW}; the next reveal needs the
 * account password again ({@code /browser/unlock}). Counted in the database under the session's row lock, so every
 * instance and every concurrent request share one count. Bearer sessions for non-browser clients are not counted.
 * {@code limit} 0 turns the budget off.
 */
@Service
public final class RevealBudget {
  public static final Duration WINDOW = Duration.ofMinutes(5);
  static final int MAX_LIMIT = 100;

  private final DataSource source;
  private final TransactionTemplate writes;
  private final Clock clock;
  private final int limit;

  @Autowired
  public RevealBudget(DataSource source, PlatformTransactionManager manager, Clock clock,
    BrowserSessionProperties properties) {
    this(source, manager, clock, properties.getRevealBudget());
  }

  RevealBudget(DataSource source, PlatformTransactionManager manager, Clock clock, int limit) {
    if (limit < 0 || limit > MAX_LIMIT)
      throw new IllegalStateException("keynest.browser-session.reveal-budget must be from 0 (off) to 100, such as 10");
    this.source = source;
    this.clock = clock;
    this.limit = limit;
    writes = new TransactionTemplate(manager);
    writes.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    writes.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    writes.setTimeout(10);
  }

  /**
   * Counts one reveal for a browser session and answers whether it may go ahead. A refused reveal is not counted.
   * Bearer sessions always may. Throws {@link Unavailable} when the database cannot answer, so a reveal is never
   * allowed uncounted.
   */
  public boolean admit(AuthenticatedSession session) {
    if (limit == 0 || session == null || session.transport() != SessionTransport.BROWSER_COOKIE)
      return true;
    return Boolean.TRUE.equals(run(() -> count(session.digest())));
  }

  /** The owner proved the password again: the session's count starts over. */
  public void reset(AuthenticatedSession session) {
    if (session == null || session.transport() != SessionTransport.BROWSER_COOKIE)
      return;
    run(() -> {
      var db = DataSourceUtils.getConnection(source);
      try (var delete = db.prepareStatement("DELETE FROM browser_session_reveals WHERE session_digest = ?")) {
        DataSourceUtils.applyTimeout(delete, source, 5);
        delete.setString(1, session.digest());
        delete.executeUpdate();
        return Boolean.TRUE;
      } finally {
        DataSourceUtils.releaseConnection(db, source);
      }
    });
  }

  private boolean count(String digest) throws SQLException {
    var db = DataSourceUtils.getConnection(source);
    try {
      // The session row lock orders concurrent reveals of one session, on every instance.
      try (var lock = db.prepareStatement(
        "SELECT expires_at FROM auth_sessions WHERE token_digest = ? AND transport_kind = ? FOR UPDATE")) {
        DataSourceUtils.applyTimeout(lock, source, 5);
        lock.setString(1, digest);
        lock.setString(2, SessionTransport.BROWSER_COOKIE.name());
        try (var row = lock.executeQuery()) {
          if (!row.next())
            return false;
        }
      }
      Instant now = clock.instant();
      var since = OffsetDateTime.ofInstant(now.minus(WINDOW), ZoneOffset.UTC);
      try (var prune = db
        .prepareStatement("DELETE FROM browser_session_reveals WHERE session_digest = ? AND revealed_at <= ?")) {
        DataSourceUtils.applyTimeout(prune, source, 5);
        prune.setString(1, digest);
        prune.setObject(2, since);
        prune.executeUpdate();
      }
      int used;
      try (var query = db.prepareStatement(
        "SELECT COUNT(*) FROM browser_session_reveals WHERE session_digest = ? AND revealed_at > ?")) {
        DataSourceUtils.applyTimeout(query, source, 5);
        query.setString(1, digest);
        query.setObject(2, since);
        try (var row = query.executeQuery()) {
          row.next();
          used = row.getInt(1);
        }
      }
      if (used >= limit)
        return false;
      try (var insert = db
        .prepareStatement("INSERT INTO browser_session_reveals (session_digest, revealed_at) VALUES (?, ?)")) {
        DataSourceUtils.applyTimeout(insert, source, 5);
        insert.setString(1, digest);
        insert.setObject(2, OffsetDateTime.ofInstant(now, ZoneOffset.UTC));
        insert.executeUpdate();
      }
      return true;
    } finally {
      DataSourceUtils.releaseConnection(db, source);
    }
  }

  @FunctionalInterface
  private interface Work {
    Boolean run() throws SQLException;
  }

  private Boolean run(Work work) {
    try {
      return writes.execute(status -> {
        try {
          return work.run();
        } catch (SQLException | RuntimeException failure) {
          // No SQL, row or digest diagnostic leaves this boundary.
          throw new Unavailable();
        }
      });
    } catch (RuntimeException failure) {
      throw new Unavailable();
    }
  }

  public static final class Unavailable extends RuntimeException {
    private static final long serialVersionUID = 1L;
    private Unavailable() {
      super("Reveal budget unavailable");
    }
  }
}
