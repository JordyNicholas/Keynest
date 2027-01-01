package dev.keynest.manager.auth;

import dev.keynest.manager.security.PasswordHashingService;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.Optional;
import java.util.function.Function;
import javax.sql.DataSource;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

/** Internal typed proof only. Transport/CSRF admission precedes this call; mutations recheck under the owner lock. */
@Service
public final class OwnerSessionProof {
  private final DataSource source;
  private final PasswordHashingService passwords;
  private final LoginAttemptLimiter attempts;
  private final Clock clock;
  private final TransactionTemplate reads;

  public OwnerSessionProof(DataSource source, PasswordHashingService passwords, LoginAttemptLimiter attempts,
    PlatformTransactionManager manager, Clock clock) {
    this.source = source;
    this.passwords = passwords;
    this.attempts = attempts;
    this.clock = clock;
    reads = new TransactionTemplate(manager);
    reads.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    reads.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    reads.setReadOnly(true);
    reads.setTimeout(10);
  }

  /**
   * Synchronous trusted callback only; consumes the password on every exit, including context refusal. Wrong passwords
   * count per session across every route that asks for one, with the sign-in limits: too many answer 429 with
   * Retry-After, before the password is checked (ADR-0033 §2).
   */
  public <T> T verify(AuthenticatedSession acting, char[] password, Function<String, T> mutation) {
    try {
      if (TransactionSynchronizationManager.isActualTransactionActive())
        throw new IllegalStateException("Owner password proof requires an independent context");
      if (password == null || password.length == 0 || password.length > 32768 || mutation == null)
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "invalid request");
      String hash = readCurrentHash(acting);
      try (var attempt = attempts.beginSessionPassword(acting.digest())) {
        if (!passwords.verifyAndClear(PasswordHashingService.Work.owner(acting.ownerId()), password, hash)) {
          attempt.failed();
          throw new ResponseStatusException(HttpStatus.FORBIDDEN, "password verification failed");
        }
        attempt.succeeded();
      }
      return mutation.apply(hash);
    } catch (ResponseStatusException fixed) {
      throw fixed;
    } catch (RuntimeException failure) {
      throw unavailable();
    } finally {
      if (password != null)
        Arrays.fill(password, '\0');
    }
  }

  /** Server-only current credential version for immediate read/proof comparison, never an elevation token or HTTP value. */
  public String readCurrentHash(AuthenticatedSession acting) {
    try {
      if (TransactionSynchronizationManager.isActualTransactionActive())
        throw new IllegalStateException("Owner session read requires an independent context");
      Optional<Snapshot> read = reads.execute(status -> lookup(acting));
      var snapshot = read == null ? null : read.orElse(null);
      if (snapshot == null || !snapshot.expiry.isAfter(clock.instant()) || !eligible(acting))
        throw denied();
      return snapshot.hash;
    } catch (ResponseStatusException fixed) {
      throw fixed;
    } catch (RuntimeException failure) {
      throw unavailable();
    }
  }

  /** Caller already holds the writable owner lock. This is a fresh persisted check, never a cached entity grant. */
  public boolean current(AuthenticatedSession acting, String verifiedHash) {
    if (!TransactionSynchronizationManager.isActualTransactionActive()
      || TransactionSynchronizationManager.isCurrentTransactionReadOnly())
      throw new IllegalStateException("Owner session check requires a writable owner transaction");
    return lookup(acting).filter(value -> value.expiry.isAfter(clock.instant()) && value.hash.equals(verifiedHash))
      .isPresent();
  }

  private boolean eligible(AuthenticatedSession acting) {
    return acting != null && acting.digest().matches("[0-9a-f]{64}") && acting.expiresAt().isAfter(clock.instant());
  }

  private Optional<Snapshot> lookup(AuthenticatedSession acting) {
    if (!eligible(acting))
      return Optional.empty();
    try {
      var db = DataSourceUtils.getConnection(source);
      try (var query = db.prepareStatement("""
        SELECT u.password_hash, s.expires_at FROM auth_sessions s JOIN users u ON u.id = s.user_id
        WHERE s.user_id = ? AND s.token_digest = ? AND s.transport_kind = ?
          AND (u.email_verified_at IS NOT NULL OR u.legacy_access_granted = TRUE)
        """)) {
        if (db.getTransactionIsolation() != java.sql.Connection.TRANSACTION_READ_COMMITTED)
          throw unavailable();
        DataSourceUtils.applyTimeout(query, source, 5);
        int remaining = query.getQueryTimeout();
        query.setQueryTimeout(remaining > 0 ? Math.min(5, remaining) : 5);
        query.setMaxRows(2);
        // Direct binding keeps owner/digest/hash diagnostics out of Spring JDBC parameter TRACE output.
        query.setObject(1, acting.ownerId());
        query.setString(2, acting.digest());
        query.setString(3, acting.transport().name());
        try (var row = query.executeQuery()) {
          if (!row.next())
            return Optional.empty();
          var snapshot = new Snapshot(row.getString("password_hash"),
            row.getObject("expires_at", OffsetDateTime.class).toInstant());
          if (row.next())
            throw unavailable();
          return snapshot.expiry.isAfter(clock.instant()) ? Optional.of(snapshot) : Optional.empty();
        }
      } finally {
        DataSourceUtils.releaseConnection(db, source);
      }
    } catch (SQLException | RuntimeException failure) {
      // Strip SQL/connection/row causes before transaction rollback diagnostics.
      throw unavailable();
    }
  }

  private record Snapshot(String hash, Instant expiry) {
    @Override
    public String toString() {
      return "OwnerProofSnapshot[redacted]";
    }
  }
  private static ResponseStatusException denied() {
    return new ResponseStatusException(HttpStatus.UNAUTHORIZED, "session unavailable");
  }
  private static IllegalStateException unavailable() {
    return new IllegalStateException("Owner session proof unavailable");
  }
}
