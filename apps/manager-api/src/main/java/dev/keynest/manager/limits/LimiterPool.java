package dev.keynest.manager.limits;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.annotation.PreDestroy;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Objects;
import java.util.Properties;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * ADR-0027 §1: the shared limits' statements run on their own small connection pool with a short statement timeout, so
 * a flood of unauthenticated requests exhausts this pool and not the one that signed-in vault requests use. The pool
 * connects to the same database as the application's pool, with the same settings, and starts on first use. A caller
 * that cannot get a connection within {@link #CONNECTION_TIMEOUT} gets a {@code DataAccessException}, which the limits
 * turn into a refusal, never into an unlimited request.
 *
 * <p>Starting the pool opens no connection, and no lock is held while a connection is opened, so a database that is down
 * when the first limited request arrives costs each request at most the connection timeout. The pool needs the
 * application pool's JDBC URL; on PostgreSQL it also sets socket and connect timeouts, so a statement cannot hang on a
 * lost network.
 */
@Component
public final class LimiterPool {
  static final int MAX_CONNECTIONS = 4;
  static final Duration CONNECTION_TIMEOUT = Duration.ofMillis(500);
  static final int QUERY_TIMEOUT_SECONDS = 2;
  static final int SOCKET_TIMEOUT_SECONDS = 5;
  static final int CONNECT_TIMEOUT_SECONDS = 2;

  private final HikariConfig base;
  private final boolean postgres;
  private final Object lock = new Object();
  private volatile HikariDataSource pool;
  private volatile JdbcTemplate jdbc;
  private volatile boolean closed;

  @Autowired
  public LimiterPool(DataSource application) {
    this(hikari(application));
  }

  /** A pool with {@code base}'s connection settings (URL, credentials, driver, schema and driver properties). */
  LimiterPool(HikariConfig base) {
    this.base = Objects.requireNonNull(base, "base");
    String url = base.getJdbcUrl();
    if (url == null)
      throw new IllegalStateException("limiter pool refused: the application pool has no JDBC URL");
    this.postgres = url.startsWith("jdbc:postgresql:");
  }

  /** A template on this pool whose statements commit on their own and time out after two seconds. */
  JdbcTemplate jdbc() {
    JdbcTemplate current = jdbc;
    if (current == null || closed)
      current = start();
    return current;
  }

  /** Whether the database is PostgreSQL, from the JDBC URL; otherwise it is H2 in PostgreSQL mode. */
  boolean postgres() {
    return postgres;
  }

  /** The pool itself, for tests that hold its connections. */
  DataSource dataSource() {
    jdbc();
    return pool;
  }

  @PreDestroy
  public void close() {
    synchronized (lock) {
      closed = true;
      if (pool != null)
        pool.close();
    }
  }

  /** Creates the pool once. Hikari opens no connection here: the first connection is opened by the first caller. */
  private JdbcTemplate start() {
    synchronized (lock) {
      if (closed)
        throw new IllegalStateException("limiter pool closed");
      if (jdbc != null)
        return jdbc;
      HikariConfig config = new HikariConfig();
      config.setPoolName("keynest-limiter");
      config.setJdbcUrl(base.getJdbcUrl());
      config.setUsername(base.getUsername());
      config.setPassword(base.getPassword());
      if (base.getDriverClassName() != null)
        config.setDriverClassName(base.getDriverClassName());
      if (base.getSchema() != null)
        config.setSchema(base.getSchema());
      if (base.getConnectionInitSql() != null)
        config.setConnectionInitSql(base.getConnectionInitSql());
      Properties properties = new Properties();
      properties.putAll(base.getDataSourceProperties());
      if (postgres) {
        properties.putIfAbsent("socketTimeout", Integer.toString(SOCKET_TIMEOUT_SECONDS));
        properties.putIfAbsent("connectTimeout", Integer.toString(CONNECT_TIMEOUT_SECONDS));
      }
      config.setDataSourceProperties(properties);
      config.setAutoCommit(true);
      config.setMinimumIdle(1);
      config.setMaximumPoolSize(MAX_CONNECTIONS);
      config.setConnectionTimeout(CONNECTION_TIMEOUT.toMillis());
      config.setValidationTimeout(Math.min(CONNECTION_TIMEOUT.toMillis(), 250));
      // A database that is down at the first limited request must refuse that request, not fail the application.
      config.setInitializationFailTimeout(-1);
      HikariDataSource created = new HikariDataSource(config);
      JdbcTemplate template = new JdbcTemplate(created);
      template.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
      pool = created;
      jdbc = template;
      return template;
    }
  }

  private static HikariConfig hikari(DataSource application) {
    Objects.requireNonNull(application, "application data source");
    if (application instanceof HikariDataSource hikari)
      return hikari;
    try {
      if (application.isWrapperFor(HikariDataSource.class))
        return application.unwrap(HikariDataSource.class);
    } catch (SQLException unavailable) {
      // Fall through to the refusal below; the message never carries connection details.
    }
    throw new IllegalStateException("limiter pool refused: the application data source is not a Hikari pool");
  }
}
