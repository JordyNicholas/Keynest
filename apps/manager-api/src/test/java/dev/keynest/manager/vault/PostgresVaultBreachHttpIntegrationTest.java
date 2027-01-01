package dev.keynest.manager.vault;

import dev.keynest.manager.testing.TestStateDirectories;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * The breach check contract (ADR-0045 §5) on real PostgreSQL 16 (Testcontainers; runs in CI, skipped without Docker). The
 * check runs in a read-only transaction, which PostgreSQL enforces and H2 does not.
 */
@Testcontainers(disabledWithoutDocker = true)
class PostgresVaultBreachHttpIntegrationTest extends VaultBreachHttpContract {
  @Container
  static final PostgreSQLContainer postgres = new PostgreSQLContainer(DockerImageName.parse("postgres:16-alpine"));

  @DynamicPropertySource
  static void database(DynamicPropertyRegistry registry) {
    registry.add("spring.datasource.url", postgres::getJdbcUrl);
    TestStateDirectories.register(registry);
    registry.add("spring.datasource.username", postgres::getUsername);
    registry.add("spring.datasource.password", postgres::getPassword);
    registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
  }
}
