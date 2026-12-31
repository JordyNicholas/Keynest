package dev.keynest.manager.vault;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** Restore plans on a migrated database, with a way to move stored expiries back, for tests. */
public final class RestorePlansFixture implements AutoCloseable {
  private final String url;
  private final String user;
  private final String password;
  private final HikariDataSource source;
  private final VaultRestorePlans plans;

  private RestorePlansFixture(String url, String user, String password) {
    this.url = url;
    this.user = user;
    this.password = password;
    HikariConfig config = new HikariConfig();
    config.setJdbcUrl(url);
    config.setUsername(user);
    config.setPassword(password);
    config.setMaximumPoolSize(8);
    source = new HikariDataSource(config);
    plans = new VaultRestorePlans(source, new DataSourceTransactionManager(source));
  }

  /**
   * Plans on a migrated H2 database of their own. When several transactions queue for the guard row, H2 2.5.250 can leave
   * them all waiting after its holder has committed, until the lock timeout. With the default of two seconds, a few such
   * waits in a row pass the plans' ten-second transaction timeout, and an issuer answers {@code RESTORE_FAILED}. A
   * quarter of a second keeps those waits short, and is still far longer than an issuer really holds the row (H2 refuses
   * a waiter when it does). PostgreSQL has no such wait.
   */
  public static RestorePlansFixture h2() {
    String url = "jdbc:h2:mem:restore-plans-" + UUID.randomUUID()
      + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=250";
    migrate(url, "sa", "");
    return new RestorePlansFixture(url, "sa", "");
  }

  /** Another instance on an already migrated database: instances that share a database share their plans. */
  public static RestorePlansFixture instance(String url, String user, String password) {
    return new RestorePlansFixture(url, user, password);
  }

  public static void migrate(String url, String user, String password) {
    Flyway.configure().dataSource(new DriverManagerDataSource(url, user, password)).locations("classpath:db/migration")
      .load().migrate();
  }

  /** A second API instance with its own pool on the same database. */
  public RestorePlansFixture another() {
    return new RestorePlansFixture(url, user, password);
  }

  public VaultRestorePlans plans() {
    return plans;
  }

  public JdbcTemplate jdbc() {
    return new JdbcTemplate(source);
  }

  /** Moves every stored expiry back by {@code seconds}, as if that much time had passed. */
  public void advance(long seconds) {
    jdbc().update(
      "UPDATE restore_plans SET expires_at = expires_at - (CAST(? AS DOUBLE PRECISION) * INTERVAL '1' SECOND)",
      seconds);
  }

  @Override
  public void close() {
    source.close();
  }
}
