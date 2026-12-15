package dev.keynest.manager.instance;

import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

@Testcontainers(disabledWithoutDocker = true)
class PostgresInstallationClaimTest extends InstallationClaimContract {
  @Container
  static final PostgreSQLContainer postgres = new PostgreSQLContainer(DockerImageName.parse("postgres:16-alpine"))
    .withDatabaseName("installation_claim").withUsername("keynest").withPassword("disposable_test");

  private static DriverManagerDataSource source;

  @Override
  DriverManagerDataSource migratedDatabase() {
    if (source == null)
      source = migrate(
        new DriverManagerDataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword()));
    return source;
  }

  @Override
  boolean takeoverWaitsForWriters() {
    return true;
  }
}
