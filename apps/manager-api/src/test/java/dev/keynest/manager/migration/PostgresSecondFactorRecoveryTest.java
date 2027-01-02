package dev.keynest.manager.migration;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.DriverManager;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * The PostgreSQL operator steps for a lost second factor (ADR-0029 §5), run through psql exactly as the operator
 * guide runs them: one transaction that refuses an address that is not one account, or an account with no second
 * factor, before it deletes anything.
 */
@Testcontainers(disabledWithoutDocker = true)
class PostgresSecondFactorRecoveryTest {
  private static final String SCRIPT = "/tmp/remove-second-factor.sql";

  @Container
  static final PostgreSQLContainer postgres = new PostgreSQLContainer(DockerImageName.parse("postgres:16-alpine"))
    .withDatabaseName("second_factor_recovery").withUsername("keynest").withPassword("disposable-test");

  @BeforeEach
  void migrate() throws Exception {
    var migrations = Flyway.configure()
      .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword()).cleanDisabled(false).load();
    migrations.clean();
    migrations.migrate();
    postgres.copyFileToContainer(
      Transferable.of(SecondFactorRecoveryFixture.script("/recovery/remove-second-factor.sql")), SCRIPT);
  }

  @Test
  void removesOnlyThatOwnersSecondFactorAndSessionsWhateverTheAddressCase() throws Exception {
    try (Connection db = connect()) {
      UUID owner = SecondFactorRecoveryFixture.owner(db, "Lost.Phone@example.invalid", true);
      UUID other = SecondFactorRecoveryFixture.owner(db, "other@example.invalid", true);
      assertThat(run("lost.phone@EXAMPLE.invalid")).isZero();
      assertThat(SecondFactorRecoveryFixture.rows(db, owner)).containsExactly(SecondFactorRecoveryFixture.removed());
      assertThat(SecondFactorRecoveryFixture.rows(db, other)).containsExactly(SecondFactorRecoveryFixture.seeded());
      assertThat(SecondFactorRecoveryFixture.users(db)).isEqualTo(2);
      // A second run finds no second factor and refuses, so a repeated command never signs the owner out again.
      assertThat(run("lost.phone@example.invalid")).isNotZero();
    }
  }

  @Test
  void refusesAnUnknownAddressAndAnAccountWithoutASecondFactorWithoutChangingAnything() throws Exception {
    try (Connection db = connect()) {
      UUID owner = SecondFactorRecoveryFixture.owner(db, "kept@example.invalid", true);
      UUID plain = SecondFactorRecoveryFixture.owner(db, "plain@example.invalid", false);
      assertThat(run("typo@example.invalid")).isNotZero();
      assertThat(run("plain@example.invalid")).isNotZero();
      assertThat(SecondFactorRecoveryFixture.rows(db, owner)).containsExactly(SecondFactorRecoveryFixture.seeded());
      assertThat(SecondFactorRecoveryFixture.rows(db, plain)).containsExactly(0, 0, 0, 2, 1, 0, 0, 0, 0, 1, 1, 1, 1, 1,
        1);
    }
  }

  @Test
  void refusesWithoutTheAddressVariable() throws Exception {
    try (Connection db = connect()) {
      UUID owner = SecondFactorRecoveryFixture.owner(db, "kept@example.invalid", true);
      int exit = postgres.execInContainer("psql", "--username", postgres.getUsername(), "--dbname",
        postgres.getDatabaseName(), "--set", "ON_ERROR_STOP=1", "--file", SCRIPT).getExitCode();
      assertThat(exit).isNotZero();
      assertThat(SecondFactorRecoveryFixture.rows(db, owner)).containsExactly(SecondFactorRecoveryFixture.seeded());
    }
  }

  private static Connection connect() throws Exception {
    return DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
  }

  private static int run(String email) throws Exception {
    // Retain only the exit status, never stdout/stderr or database contents.
    return postgres.execInContainer("psql", "--username", postgres.getUsername(), "--dbname",
      postgres.getDatabaseName(), "--set", "ON_ERROR_STOP=1", "--set", "owner_email=" + email, "--file", SCRIPT)
      .getExitCode();
  }
}
