package dev.keynest.manager.vault;

import dev.keynest.manager.testing.TestStateDirectories;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/** As {@link H2BrowserNativeExportTest}: the export's own checks, with the rollback anchor off. */
@Testcontainers(disabledWithoutDocker = true)
@DirtiesContext
@SpringBootTest(properties = {"keynest.vault.anchor.enabled=false",
  "spring.datasource.hikari.transaction-isolation=TRANSACTION_REPEATABLE_READ",
  "keynest.password-hashing.max-concurrent=4"})
class PostgresBrowserNativeExportTest extends BrowserNativeExportContract {
  @Container
  static final PostgreSQLContainer postgres = new PostgreSQLContainer(DockerImageName.parse("postgres:16-alpine"))
    .withDatabaseName("browser_export").withUsername("keynest").withPassword("disposable-test");
  @DynamicPropertySource
  static void database(DynamicPropertyRegistry registry) {
    registry.add("spring.datasource.url", postgres::getJdbcUrl);
    TestStateDirectories.register(registry);
    registry.add("spring.datasource.username", postgres::getUsername);
    registry.add("spring.datasource.password", postgres::getPassword);
    registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
  }
}
