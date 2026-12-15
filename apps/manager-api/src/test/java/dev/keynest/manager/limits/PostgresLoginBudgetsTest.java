package dev.keynest.manager.limits;

import com.zaxxer.hikari.HikariConfig;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

@Testcontainers(disabledWithoutDocker = true)
class PostgresLoginBudgetsTest extends LoginBudgetsContract {
  @Container
  static final PostgreSQLContainer postgres = new PostgreSQLContainer(DockerImageName.parse("postgres:16-alpine"))
    .withDatabaseName("login_budgets").withUsername("keynest").withPassword("disposable_test");

  private static HikariConfig database;

  @Override
  HikariConfig database() {
    if (database == null)
      database = LimitsFixture.migrated(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
    return database;
  }
}
