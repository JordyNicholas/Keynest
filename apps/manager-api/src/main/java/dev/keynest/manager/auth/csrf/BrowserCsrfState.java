package dev.keynest.manager.auth.csrf;

import dev.keynest.manager.auth.SessionTokenDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Internal persistence only. No cookie issuer, request admission/filter or authentication grant. */
@Service
public class BrowserCsrfState {
  private final JdbcTemplate jdbc;
  private final TransactionTemplate transactions;
  private final Clock clock;
  private final Limits limits;

  @Autowired
  public BrowserCsrfState(DataSource source, PlatformTransactionManager manager, Clock clock) {
    this(source, manager, clock, Limits.DEFAULT);
  }

  BrowserCsrfState(DataSource source, PlatformTransactionManager manager, Clock clock, Limits limits) {
    jdbc = new JdbcTemplate(source);
    jdbc.setQueryTimeout(5);
    transactions = new TransactionTemplate(manager);
    transactions.setTimeout(10);
    transactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    this.clock = clock;
    this.limits = limits;
  }

  /** Fresh server-generated bootstrap digest only; reads/reuse never call admission. Input is cleared. */
  public Admission admitBootstrap(String digest, char[] expected, String trustedClient) {
    try {
      validateDigest(digest);
      validateValue(expected);
      if (trustedClient == null || trustedClient.isBlank() || trustedClient.length() > 128
        || trustedClient.chars().anyMatch(c -> c < 33 || c > 126))
        throw invalid();
      requireIndependent();
      String client = SessionTokenDigest.digest(trustedClient);
      return transaction(() -> gated(now -> {
        prune(now);
        if (count("SELECT COUNT(*) FROM browser_csrf_bootstraps WHERE binding_digest = ?", digest) != 0)
          return Admission.EXISTS;
        if (count("SELECT COUNT(*) FROM browser_csrf_bootstraps") >= limits.bootstraps())
          return Admission.BOOTSTRAP_CAPACITY;
        if (count("SELECT COUNT(*) FROM browser_csrf_admissions WHERE accepted_at > ?",
          utc(now.minusSeconds(60))) >= limits.globalMinute())
          return Admission.GLOBAL_LIMIT;
        if (count("SELECT COUNT(*) FROM browser_csrf_admissions WHERE client_key = ? AND accepted_at > ?", client,
          utc(now.minusSeconds(60))) >= limits.clientMinute())
          return Admission.CLIENT_LIMIT;
        if (count("SELECT COUNT(*) FROM browser_csrf_admissions") >= limits.events())
          return Admission.EVENT_CAPACITY;
        boolean existing = count("SELECT COUNT(*) FROM browser_csrf_clients WHERE client_key = ?", client) != 0;
        if (!existing && count("SELECT COUNT(*) FROM browser_csrf_clients") >= limits.clients())
          return Admission.CLIENT_CAPACITY;
        if (existing)
          update("UPDATE browser_csrf_clients SET touched_at = ? WHERE client_key = ?", utc(now), client);
        else
          update("INSERT INTO browser_csrf_clients (client_key, touched_at) VALUES (?, ?)", client, utc(now));
        update("INSERT INTO browser_csrf_admissions (id, client_key, accepted_at) VALUES (?, ?, ?)", UUID.randomUUID(),
          client, utc(now));
        update("""
          INSERT INTO browser_csrf_bootstraps (binding_digest, csrf_value, created_at, expires_at) VALUES (?, ?, ?, ?)
          """, digest, new String(expected), utc(now), utc(now.plusSeconds(300)));
        return Admission.ACCEPTED;
      }));
    } finally {
      clear(expected);
    }
  }

  /** Read-only in effect: no gate touch, quota update, refresh, token rotation or lazy allocation. */
  public Optional<StoredValue> loadBootstrap(String digest) {
    validateDigest(digest);
    requireIndependent();
    return transaction(() -> query("""
      SELECT csrf_value, expires_at FROM browser_csrf_bootstraps WHERE binding_digest = ? AND expires_at > ?
      """, this::value, digest, utc(now())).stream().findFirst());
  }

  public Optional<StoredValue> loadSession(String digest) {
    validateDigest(digest);
    requireIndependent();
    return transaction(() -> query("""
      SELECT b.csrf_value, b.expires_at FROM browser_csrf_sessions b JOIN auth_sessions s
        ON s.token_digest = b.session_digest
      WHERE b.session_digest = ? AND b.expires_at > ? AND s.expires_at > ? AND s.transport_kind = 'BROWSER_COOKIE'
      """, this::value, digest, utc(now()), utc(now())).stream().findFirst());
  }

  /** Must join issuance's writable owner transaction after password work, never authenticate by itself. */
  public boolean consumeBootstrap(UUID owner, String digest) {
    validateDigest(digest);
    if (owner == null)
      throw invalid();
    requireOwnerTransaction();
    return transaction(() -> {
      if (!lockOwner(owner))
        return false;
      return gated(now -> update("DELETE FROM browser_csrf_bootstraps WHERE binding_digest = ? AND expires_at > ?",
        digest, utc(now)) == 1);
    });
  }

  /**
   * Joins the password step of a sign-in with a second factor (ADR-0029 §3): keeps a live bootstrap until at least
   * {@code until}, so the code step gets the challenge's whole lifetime however early the bootstrap was issued. Never
   * shortens it, and never extends it more than five minutes ahead. False when the bootstrap is gone.
   */
  public boolean extendBootstrap(UUID owner, String digest, Instant until) {
    validateDigest(digest);
    Instant asked = now();
    if (owner == null || until == null || !until.isAfter(asked) || until.isAfter(asked.plusSeconds(300)))
      throw invalid();
    requireOwnerTransaction();
    return transaction(() -> {
      if (!lockOwner(owner))
        return false;
      return gated(now -> {
        return update("""
          UPDATE browser_csrf_bootstraps SET expires_at = CASE WHEN expires_at < ? THEN ? ELSE expires_at END
          WHERE binding_digest = ? AND expires_at > ?
          """, utc(until), utc(until), digest, utc(now)) == 1;
      });
    });
  }

  /** Joins issuance atomically; capacity/conflict/failure aborts its transaction. Input is always cleared. */
  public void bindSession(UUID owner, String digest, char[] expected) {
    try {
      validateDigest(digest);
      validateValue(expected);
      if (owner == null)
        throw invalid();
      requireOwnerTransaction();
      transaction(() -> {
        if (!lockOwner(owner))
          throw new Unavailable();
        return gated(now -> {
          prune(now);
          if (count("SELECT COUNT(*) FROM browser_csrf_sessions") >= limits.sessions()
            || count("SELECT COUNT(*) FROM browser_csrf_sessions WHERE session_digest = ?", digest) != 0)
            throw new Unavailable();
          int changed = update("""
            INSERT INTO browser_csrf_sessions (session_digest, csrf_value, created_at, expires_at)
            SELECT token_digest, ?, ?, expires_at FROM auth_sessions
            WHERE token_digest = ? AND user_id = ? AND transport_kind = 'BROWSER_COOKIE' AND expires_at > ?
            """, new String(expected), utc(now), digest, owner, utc(now));
          if (changed != 1)
            throw new Unavailable();
          return true;
        });
      });
    } finally {
      clear(expected);
    }
  }

  /** The clear route revokes bootstrap state here; it cannot revoke or authenticate an account session. */
  public void removeBootstrap(String digest) {
    validateDigest(digest);
    requireIndependent();
    transaction(() -> gated(now -> update("DELETE FROM browser_csrf_bootstraps WHERE binding_digest = ?", digest)));
  }

  /** Scheduled maintenance (BrowserCsrfMaintenance); never more than the shared batch budget in one transaction. */
  public int cleanBatch() {
    requireIndependent();
    return transaction(() -> gated(this::prune));
  }

  private int prune(Instant now) {
    // A request that began before the expiry may be moving it right now, in a transaction of at most 10 seconds
    // (AuthenticatedSessionResolver.extend). Wait it out; reads refuse an expired binding meanwhile.
    Instant settled = now.minusSeconds(60);
    int changed = update("""
      DELETE FROM browser_csrf_bootstraps WHERE binding_digest IN (SELECT binding_digest FROM browser_csrf_bootstraps
        WHERE expires_at <= ? ORDER BY expires_at, binding_digest LIMIT ?)
      """, utc(now), limits.batch());
    if (changed < limits.batch())
      changed += update("""
        DELETE FROM browser_csrf_sessions WHERE session_digest IN (SELECT b.session_digest FROM browser_csrf_sessions b
          WHERE b.expires_at <= ? OR NOT EXISTS (SELECT 1 FROM auth_sessions s WHERE s.token_digest = b.session_digest
            AND s.transport_kind = 'BROWSER_COOKIE' AND s.expires_at > ?)
          ORDER BY b.expires_at, b.session_digest LIMIT ?)
        """, utc(settled), utc(settled), limits.batch() - changed);
    if (changed < limits.batch())
      changed += update("""
        DELETE FROM browser_csrf_admissions WHERE id IN (SELECT id FROM browser_csrf_admissions
          WHERE accepted_at <= ? ORDER BY accepted_at, id LIMIT ?)
        """, utc(now.minusSeconds(3600)), limits.batch() - changed);
    if (changed < limits.batch())
      changed += update(
        """
          DELETE FROM browser_csrf_clients WHERE client_key IN (SELECT c.client_key FROM browser_csrf_clients c
            WHERE c.touched_at <= ? AND NOT EXISTS (SELECT 1 FROM browser_csrf_admissions a WHERE a.client_key = c.client_key)
            ORDER BY c.touched_at, c.client_key LIMIT ?)
          """,
        utc(now.minusSeconds(3600)), limits.batch() - changed);
    return changed;
  }

  private <T> T transaction(Supplier<T> work) {
    try {
      return transactions.execute(status -> {
        try {
          Integer isolation = jdbc.execute((ConnectionCallback<Integer>) Connection::getTransactionIsolation);
          if (TransactionSynchronizationManager.isCurrentTransactionReadOnly()
            || !Objects.equals(isolation, Connection.TRANSACTION_READ_COMMITTED))
            throw new Unavailable();
          return work.get();
        } catch (RuntimeException failure) {
          // Sanitize before TransactionTemplate can log an application cause on a rollback failure.
          throw new Unavailable();
        }
      });
    } catch (RuntimeException failure) {
      throw new Unavailable();
    }
  }

  private <T> T gated(Function<Instant, T> work) {
    if (update("UPDATE browser_csrf_gate SET turn = NOT turn WHERE id = 1") != 1)
      throw new Unavailable();
    return work.apply(now());
  }

  private boolean lockOwner(UUID owner) {
    return !query("SELECT id FROM users WHERE id = ? FOR UPDATE", (row, index) -> row.getObject(1, UUID.class), owner)
      .isEmpty();
  }

  private int count(String query, Object... parameters) {
    // PostgreSQL COUNT is BIGINT; typed getObject(Integer.class) rejects that result type.
    var rows = query(query, (row, index) -> {
      long value = row.getLong(1);
      return row.wasNull() ? null : Math.toIntExact(value);
    }, parameters);
    Integer count = rows.size() == 1 ? rows.getFirst() : null;
    if (count == null)
      throw new Unavailable();
    return count;
  }

  /** Direct parameter binding avoids StatementCreatorUtils TRACE logging of nonces and lookup metadata. */
  private <T> T statement(String sql, StatementWork<T> work, Object... parameters) {
    return jdbc.execute((ConnectionCallback<T>) connection -> {
      try (var prepared = connection.prepareStatement(sql)) {
        DataSourceUtils.applyTimeout(prepared, jdbc.getDataSource(), 5);
        int remaining = prepared.getQueryTimeout();
        prepared.setQueryTimeout(remaining > 0 ? Math.min(5, remaining) : 5);
        for (int i = 0; i < parameters.length; i++)
          prepared.setObject(i + 1, parameters[i]);
        return work.run(prepared);
      } catch (SQLException | RuntimeException failure) {
        // No SQL translator/rollback logger receives a sensitive driver or mapper cause.
        throw new Unavailable();
      }
    });
  }

  private int update(String sql, Object... parameters) {
    return statement(sql, PreparedStatement::executeUpdate, parameters);
  }

  private <T> List<T> query(String sql, RowMapper<T> mapper, Object... parameters) {
    return statement(sql, prepared -> {
      var values = new ArrayList<T>();
      try (var rows = prepared.executeQuery()) {
        for (int index = 0; rows.next(); index++)
          values.add(mapper.mapRow(rows, index));
      }
      return values;
    }, parameters);
  }

  @FunctionalInterface
  private interface StatementWork<T> {
    T run(PreparedStatement prepared) throws SQLException;
  }

  private StoredValue value(ResultSet row, int ignored) throws SQLException {
    return new StoredValue(row.getString("csrf_value"), row.getObject("expires_at", OffsetDateTime.class).toInstant(),
      clock);
  }

  private Instant now() {
    return clock.instant().truncatedTo(ChronoUnit.MICROS);
  }

  private static OffsetDateTime utc(Instant value) {
    return value.atOffset(ZoneOffset.UTC);
  }

  private static void validateDigest(String digest) {
    if (digest == null || !digest.matches("[0-9a-f]{64}"))
      throw invalid();
  }

  private static void validateValue(char[] value) {
    if (value == null || value.length == 0 || value.length > 512)
      throw invalid();
    for (char c : value)
      if (c < 33 || c > 126)
        throw invalid();
  }

  private static void clear(char[] value) {
    if (value != null)
      Arrays.fill(value, '\0');
  }

  private static IllegalArgumentException invalid() {
    return new IllegalArgumentException("Invalid browser CSRF state input");
  }

  private static void requireIndependent() {
    if (TransactionSynchronizationManager.isActualTransactionActive())
      throw new IllegalStateException("Browser CSRF operation requires an independent transaction");
  }

  private static void requireOwnerTransaction() {
    if (!TransactionSynchronizationManager.isActualTransactionActive()
      || TransactionSynchronizationManager.isCurrentTransactionReadOnly())
      throw new IllegalStateException("Browser CSRF mutation requires a writable owner transaction");
  }

  public enum Admission {
    ACCEPTED, EXISTS, CLIENT_LIMIT, GLOBAL_LIMIT, BOOTSTRAP_CAPACITY, CLIENT_CAPACITY, EVENT_CAPACITY
  }

  public static final class Unavailable extends RuntimeException {
    private static final long serialVersionUID = 1L;
    private Unavailable() {
      super("Browser CSRF state unavailable");
    }
  }

  /** Expected synchronizer value only, never a usable cookie credential or authentication proof. */
  public static final class StoredValue implements AutoCloseable {
    private final char[] value;
    private final Instant expiresAt;
    private final Clock clock;
    private boolean closed;

    private StoredValue(String value, Instant expiresAt, Clock clock) {
      this.value = value.toCharArray();
      this.expiresAt = expiresAt;
      this.clock = clock;
    }

    public synchronized <T> T useValue(Function<char[], T> consumer) {
      if (closed || !expiresAt.isAfter(clock.instant())) {
        close();
        throw new Unavailable();
      }
      char[] copy = value.clone();
      try {
        return consumer.apply(copy);
      } catch (RuntimeException failure) {
        throw new Unavailable();
      } finally {
        clear(copy);
      }
    }

    @Override
    public synchronized void close() {
      clear(value);
      closed = true;
    }

    @Override
    public String toString() {
      return "StoredCsrfValue[redacted]";
    }
  }

  record Limits(int bootstraps, int sessions, int clients, int events, int clientMinute, int globalMinute, int batch) {
    static final Limits DEFAULT = new Limits(4096, 10000, 4096, 8192, 10, 120, 200);
    Limits {
      if (bootstraps < 1 || bootstraps > 4096 || sessions < 1 || sessions > 10000 || clients < 1 || clients > 4096
        || events < 1 || events > 8192 || clientMinute < 1 || clientMinute > 10 || globalMinute < 1
        || globalMinute > 120 || batch < 1 || batch > 200)
        throw new IllegalArgumentException("Invalid browser CSRF bounds");
    }
  }
}
