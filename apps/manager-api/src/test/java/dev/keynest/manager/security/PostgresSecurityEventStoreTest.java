package dev.keynest.manager.security;

import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

@Testcontainers(disabledWithoutDocker = true)
class PostgresSecurityEventStoreTest extends SecurityEventStoreContract {
  @Container
  static final PostgreSQLContainer postgres = new PostgreSQLContainer(DockerImageName.parse("postgres:16-alpine"))
    .withDatabaseName("security_events").withUsername("keynest").withPassword("disposable_test");

  @Override
  String[] database() {
    return new String[]{postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword()};
  }
}
