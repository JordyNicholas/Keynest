package dev.keynest.manager.auth;

import java.sql.SQLException;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** Fresh internal entry lookup only; current HTTP authentication does not call this foundation. */
@Service
public final class AuthenticatedSessionResolver {
  private final DataSource source;
  private final TransactionTemplate reads;
  private final Clock clock;

  public AuthenticatedSessionResolver(DataSource source, PlatformTransactionManager manager, Clock clock) {
    this.source = source;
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
