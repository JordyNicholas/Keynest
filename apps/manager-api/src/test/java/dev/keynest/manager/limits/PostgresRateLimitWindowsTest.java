package dev.keynest.manager.limits;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariConfig;
import dev.keynest.manager.limits.RateLimitWindows.Outcome;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

@Testcontainers(disabledWithoutDocker = true)
class PostgresRateLimitWindowsTest extends RateLimitWindowsContract {
  @Container
  static final PostgreSQLContainer postgres = new PostgreSQLContainer(DockerImageName.parse("postgres:16-alpine"))
    .withDatabaseName("rate_limits").withUsername("keynest").withPassword("disposable_test");

  private static HikariConfig database;

  @Override
  HikariConfig database() {
    if (database == null)
      database = LimitsFixture.migrated(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
    return database;
  }

  @Test
  void aStatementBlockedByALockTimesOutAndRefuses() throws Exception {
    RateLimitWindows windows = instance();
    assertThat(windows.hit(ROUTE, CLIENT)).isEqualTo(Outcome.ALLOWED);
    try (
      Connection holder = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(),
        postgres.getPassword());
      Statement statement = holder.createStatement()) {
      holder.setAutoCommit(false);
      statement.execute("LOCK TABLE rate_limit_windows IN ACCESS EXCLUSIVE MODE");
      long started = System.nanoTime();
      assertThat(windows.hit(ROUTE, CLIENT)).isEqualTo(Outcome.UNAVAILABLE);
      assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(4));
      holder.rollback();
    }
    assertThat(windows.hit(ROUTE, CLIENT)).isEqualTo(Outcome.ALLOWED);
    assertThat(hits()).containsExactly(2);
  }
}
