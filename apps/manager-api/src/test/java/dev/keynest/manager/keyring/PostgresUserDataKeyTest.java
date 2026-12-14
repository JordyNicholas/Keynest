package dev.keynest.manager.keyring;

import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.attribute.PosixFilePermissions;

/** The data key suite on PostgreSQL with the rollback anchor off, so its row swaps reach the data key checks. */
@Testcontainers(disabledWithoutDocker = true)
@DirtiesContext
@SpringBootTest(properties = {"keynest.keyring.enabled=true", "keynest.vault.anchor.enabled=false",
  "keynest.rate-limit.enabled=false", "keynest.keyring.reseal.interval-millis=3600000"})
class PostgresUserDataKeyTest extends UserDataKeyContract {
  @Container
  static final PostgreSQLContainer postgres = new PostgreSQLContainer(DockerImageName.parse("postgres:16-alpine"))
    .withDatabaseName("user_data_keys").withUsername("keynest").withPassword("disposable_test");

  @DynamicPropertySource
  static void database(DynamicPropertyRegistry registry) {
    registry.add("spring.datasource.url", postgres::getJdbcUrl);
    registry.add("spring.datasource.username", postgres::getUsername);
    registry.add("spring.datasource.password", postgres::getPassword);
    registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
    try {
      // A persistent database needs a real, owner-only state directory for the keyring.
      registry.add("keynest.state-dir", Files.createTempDirectory("keynest-state-",
        PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))::toString);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
