package dev.keynest.manager.auth;

import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** Fresh internal entry lookup and, for browser sessions, the sliding expiry of ADR-0033 §2. */
@Service
public final class AuthenticatedSessionResolver {
  private final DataSource source;
  private final TransactionTemplate reads;
  private final Clock clock;
  private final TransactionTemplate writes;
  private final BrowserSessionLimits limits;

  /** With the default browser session limits (30 minutes idle, 12 hours in all). */
  public AuthenticatedSessionResolver(DataSource source, PlatformTransactionManager manager, Clock clock) {
    this(source, manager, clock, new BrowserSessionLimits(Duration.ofMinutes(30), Duration.ofHours(12)));
  }

  @Autowired
  public AuthenticatedSessionResolver(DataSource source, PlatformTransactionManager manager, Clock clock,
    BrowserSessionLimits limits) {
    this.source = source;
    this.limits = java.util.Objects.requireNonNull(limits, "limits");
    writes = new TransactionTemplate(manager);
    writes.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    writes.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    writes.setTimeout(10);
    reads = new TransactionTemplate(manager);
    reads.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    reads.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    reads.setReadOnly(true);
    reads.setTimeout(10);
    this.clock = clock;
  }

  /** Caller supplies the reviewed parser's digest and selected namespace, never a body-selected mode. */
  public Optional<AuthenticatedSession> resolve(String digest, SessionTransport transport) {
    if (digest == null || !digest.matches("[0-9a-f]{64}") || transport == null)
      throw new IllegalArgumentException("Invalid session lookup");
    try {
      Optional<AuthenticatedSession> resolved = reads.execute(status -> {
        try {
          return lookup(digest, transport);
        } catch (SQLException | RuntimeException failure) {
          // Sanitize before framework rollback/diagnostics, including connection acquisition.
          throw new Unavailable();
        }
      });
      // A slow query/commit cannot return authority that expired during the read.
      return resolved == null ? Optional.empty() : resolved.filter(value -> value.expiresAt().isAfter(clock.instant()));
    } catch (RuntimeException failure) {
      // Includes acquisition, SQL, suspension/resume and commit failures; never propagate row/parameter diagnostics.
      throw new Unavailable();
    }
  }

  /**
   * ADR-0033 §2: an owner request through browser-session authority moves a live browser session's expiry to the
   * idle limit from now, never past its total lifetime. An expiry beyond what the limits allow is lowered at once; a
   * gain is written only when it is worth at least a minute. The session's CSRF value
   * moves with it, so the caller must have verified that value already. Returns whether the session is still live; a
   * database failure throws {@link Unavailable}.
   */
  public boolean extend(AuthenticatedSession session) {
    if (session == null || session.transport() != SessionTransport.BROWSER_COOKIE
      || !session.digest().matches("[0-9a-f]{64}"))
      throw new IllegalArgumentException("Invalid session extension");
    try {
      Boolean live = writes.execute(status -> {
        try {
          return touch(session.digest());
        } catch (SQLException | RuntimeException failure) {
          throw new Unavailable();
        }
      });
      return Boolean.TRUE.equals(live);
    } catch (RuntimeException failure) {
      throw new Unavailable();
    }
  }

  private boolean touch(String digest) throws SQLException {
    var db = DataSourceUtils.getConnection(source);
    try {
      Instant now = clock.instant();
      Instant created;
      Instant expires;
      try (var query = db.prepareStatement(
        "SELECT created_at, expires_at FROM auth_sessions WHERE token_digest = ? AND transport_kind = ?")) {
        DataSourceUtils.applyTimeout(query, source, 5);
        query.setMaxRows(2);
        // Bind directly: Spring JDBC parameter TRACE logging must not print the session digest.
        query.setString(1, digest);
        query.setString(2, SessionTransport.BROWSER_COOKIE.name());
        try (var row = query.executeQuery()) {
          if (!row.next())
            return false;
          created = row.getObject("created_at", OffsetDateTime.class).toInstant();
          expires = row.getObject("expires_at", OffsetDateTime.class).toInstant();
          if (row.next())
            throw new Unavailable();
        }
      }
      if (!expires.isAfter(now))
        return false;
      var target = limits.expiry(created, now);
      // A later expiry than the limits allow (a session from before them, or limits lowered since) comes down at once,
      // and a gain is written; either only when it moves the expiry by at least a minute, so clock skew between
      // instances does not write on every request. As target is never past the lifetime, neither is the expiry.
      if (!target.isBefore(expires.minus(BrowserSessionLimits.EXTEND_STEP))
        && target.compareTo(expires.plus(BrowserSessionLimits.EXTEND_STEP)) < 0)
        return true;
      try (var update = db.prepareStatement(
        "UPDATE auth_sessions SET expires_at = ? WHERE token_digest = ? AND transport_kind = ? AND expires_at = ?")) {
        DataSourceUtils.applyTimeout(update, source, 5);
        update.setObject(1, OffsetDateTime.ofInstant(target, ZoneOffset.UTC));
        update.setString(2, digest);
        update.setString(3, SessionTransport.BROWSER_COOKIE.name());
        update.setObject(4, OffsetDateTime.ofInstant(expires, ZoneOffset.UTC));
        // Guarded by the expiry read above: a concurrent request that already moved it wins, and this one changes nothing.
        if (update.executeUpdate() == 1 && target.isAfter(now))
          moveCsrfExpiry(db, digest, target);
      }
      return target.isAfter(now);
    } finally {
      DataSourceUtils.releaseConnection(db, source);
    }
  }

  /** The session's CSRF value ends with the session; otherwise an active session is refused once that value expires. */
  private void moveCsrfExpiry(java.sql.Connection db, String digest, Instant target) throws SQLException {
    try (var update = db.prepareStatement("UPDATE browser_csrf_sessions SET expires_at = ? WHERE session_digest = ?")) {
      DataSourceUtils.applyTimeout(update, source, 5);
      update.setObject(1, OffsetDateTime.ofInstant(target, ZoneOffset.UTC));
      update.setString(2, digest);
      update.executeUpdate();
    }
  }

  private Optional<AuthenticatedSession> lookup(String digest, SessionTransport transport) throws SQLException {
    // JDBC avoids JPA's identity cache; REQUIRES_NEW avoids the caller's old database snapshot.
    var db = DataSourceUtils.getConnection(source);
    try (var query = db.prepareStatement("""
      SELECT s.user_id, s.expires_at FROM auth_sessions s JOIN users u ON u.id = s.user_id
      WHERE s.token_digest = ? AND s.transport_kind = ?
        AND (u.email_verified_at IS NOT NULL OR u.legacy_access_granted = TRUE)
      """)) {
      DataSourceUtils.applyTimeout(query, source, 5);
      // Spring's remaining transaction timeout overrides the supplied statement timeout.
      int remaining = query.getQueryTimeout();
      query.setQueryTimeout(remaining > 0 ? Math.min(5, remaining) : 5);
      query.setMaxRows(2);
      // Bind directly: Spring JDBC parameter TRACE logging must not print the lookup digest.
      query.setString(1, digest);
      query.setString(2, transport.name());
      try (var row = query.executeQuery()) {
        if (!row.next())
          return Optional.empty();
        var result = new AuthenticatedSession(row.getObject("user_id", UUID.class), digest,
          row.getObject("expires_at", OffsetDateTime.class).toInstant(), transport);
        if (row.next())
          throw new Unavailable();
        return Optional.of(result);
      }
    } finally {
      DataSourceUtils.releaseConnection(db, source);
    }
  }

  public static final class Unavailable extends RuntimeException {
    private static final long serialVersionUID = 1L;
    private Unavailable() {
      super("Session lookup unavailable");
    }
  }
}
