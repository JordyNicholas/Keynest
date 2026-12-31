package dev.keynest.manager.keyring;

import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

@Testcontainers(disabledWithoutDocker = true)
class PostgresKeyringSavedAiKeyTest extends KeyringSavedAiKeyContract {
  @Container
  static final PostgreSQLContainer postgres = new PostgreSQLContainer(DockerImageName.parse("postgres:16-alpine"))
    .withDatabaseName("saved_ai_keys").withUsername("keynest").withPassword("disposable_test");
  private static final Set<String> CREATED = new HashSet<>();

  @Override
  List<String> database(String name) {
    if (CREATED.add(name)) {
      try (var db = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
        var sql = db.createStatement()) {
        sql.execute("CREATE DATABASE \"" + name + "\"");
      } catch (SQLException e) {
        throw new IllegalStateException("test database", e);
      }
    }
    return List.of("--spring.datasource.url=" + postgres.getJdbcUrl().replace("/saved_ai_keys", "/" + name),
      "--spring.datasource.username=" + postgres.getUsername(),
      "--spring.datasource.password=" + postgres.getPassword(),
      "--spring.datasource.driver-class-name=org.postgresql.Driver");
  }
}
