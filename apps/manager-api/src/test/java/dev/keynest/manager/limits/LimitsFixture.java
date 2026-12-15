package dev.keynest.manager.limits;

import com.zaxxer.hikari.HikariConfig;
import dev.keynest.manager.config.RateLimitProperties;
import dev.keynest.manager.keyring.LimitsKey;
import java.time.Duration;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** Shared rate limits on a fresh migrated H2 database, for tests outside this package. */
public final class LimitsFixture {
  private LimitsFixture() {
  }

  /** The connection settings of a migrated H2 database of its own. */
  public static HikariConfig h2() {
    String url = "jdbc:h2:mem:limits-" + UUID.randomUUID() + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1";
    return migrated(url, "sa", "");
  }

  static HikariConfig migrated(String url, String user, String password) {
    Flyway.configure().dataSource(new DriverManagerDataSource(url, user, password)).locations("classpath:db/migration")
      .load().migrate();
    HikariConfig config = new HikariConfig();
    config.setJdbcUrl(url);
    config.setUsername(user);
    config.setPassword(password);
    return config;
  }

  public static RateLimitWindows windows(RateLimitProperties properties, LimitsKey key) {
    return new RateLimitWindows(new LimiterPool(h2()), key, properties, Duration.ZERO);
  }

  /** Windows whose pool is closed, so every check is unavailable. */
  public static RateLimitWindows unavailable(RateLimitProperties properties, LimitsKey key) {
    LimiterPool pool = new LimiterPool(h2());
    pool.close();
    return new RateLimitWindows(pool, key, properties, Duration.ZERO);
  }
}
