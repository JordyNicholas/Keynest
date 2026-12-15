package dev.keynest.manager;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/** Two API servers sharing one PostgreSQL database (ADR-0027 evidence 1). Runs in CI, where Docker is available. */
@Testcontainers(disabledWithoutDocker = true)
class PostgresTwoInstanceTest extends TwoInstanceContract {
  private static final String DEFAULT = "keynest_default";
  @Container
  static final PostgreSQLContainer postgres = new PostgreSQLContainer(DockerImageName.parse("postgres:16-alpine"))
    .withDatabaseName(DEFAULT).withUsername("keynest").withPassword(UUID.randomUUID().toString());
  private final Set<String> created = new HashSet<>();

  @Override
  synchronized List<String> database(String name) throws Exception {
    if (created.add(name)) {
      var create = postgres.execInContainer("createdb", "--username", postgres.getUsername(), name);
      if (create.getExitCode() != 0)
        throw new IllegalStateException("could not create test database " + name);
    }
    return List.of("--spring.datasource.url=" + postgres.getJdbcUrl().replace(DEFAULT, name),
      "--spring.datasource.username=" + postgres.getUsername(),
      "--spring.datasource.password=" + postgres.getPassword(),
      "--spring.datasource.driver-class-name=org.postgresql.Driver");
  }
}
