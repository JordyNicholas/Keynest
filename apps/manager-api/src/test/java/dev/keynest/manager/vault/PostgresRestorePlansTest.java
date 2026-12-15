package dev.keynest.manager.vault;

import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

@Testcontainers(disabledWithoutDocker = true)
class PostgresRestorePlansTest extends RestorePlansContract {
  @Container
  static final PostgreSQLContainer postgres = new PostgreSQLContainer(DockerImageName.parse("postgres:16-alpine"))
    .withDatabaseName("restore_plans").withUsername("keynest").withPassword("disposable_test");

  private static boolean migrated;

  @Override
  RestorePlansFixture database() {
    if (!migrated) {
      RestorePlansFixture.migrate(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
      migrated = true;
    }
    return RestorePlansFixture.instance(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
  }
}
