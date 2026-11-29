package dev.keynest.manager.migration;

import static org.assertj.core.api.Assertions.assertThat;

import dev.keynest.manager.auth.SessionTokenDigest;
import java.nio.charset.StandardCharsets;
import java.sql.DriverManager;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/** Updated recovery still supports V9/V10/V11 and atomically refuses partially restored V11 state. */
@Testcontainers(disabledWithoutDocker = true)
class PostgresCsrfRecoveryCompatibilityTest {
  @Container
  static final PostgreSQLContainer postgres = new PostgreSQLContainer(DockerImageName.parse("postgres:16-alpine"))
    .withDatabaseName("csrf_recovery").withUsername("keynest").withPassword("disposable-test");

  @Test
  void v9ThroughV11RecoveryWorksAndPartialV11SchemaCannotPartlyRevokeAuthority() throws Exception {
    for (String version : java.util.List.of("9", "10", "11")) {
      var migrations = Flyway.configure()
        .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword()).cleanDisabled(false)
        .target(version).load();
      migrations.clean();
      migrations.migrate();
      String script;
      try (var input = getClass().getResourceAsStream("/recovery/invalidate-restored-authority.sql")) {
        if (input == null)
          throw new IllegalStateException("recovery resource missing");
        script = new String(input.readAllBytes(), StandardCharsets.UTF_8);
      }
      try (
        var db = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())) {
        UUID owner = UUID.randomUUID();
        try (var sql = db.prepareStatement(
          "INSERT INTO users (id,email,password_hash,created_at,legacy_access_granted) VALUES (?,?,?,CURRENT_TIMESTAMP,TRUE)")) {
          sql.setObject(1, owner);
          sql.setString(2, "recovery@example.invalid");
          sql.setString(3, "synthetic-unused-hash");
          sql.executeUpdate();
        }
        seed(db, owner);
        assertThat(run(script)).isEqualTo(0);
        try (var sql = db.createStatement(); var row = sql.executeQuery("SELECT COUNT(*) FROM auth_sessions")) {
          assertThat(row.next()).isTrue();
          assertThat(row.getInt(1)).isZero();
        }
        seed(db, owner);
        try (var sql = db.createStatement()) {
          if (version.equals("11"))
            sql.execute("DROP TABLE browser_csrf_sessions");
          else
            sql.execute("CREATE TABLE browser_csrf_gate (id INTEGER PRIMARY KEY)");
        }
        assertThat(run(script) != 0).isTrue();
        try (var sql = db.createStatement(); var row = sql.executeQuery("SELECT COUNT(*) FROM auth_sessions")) {
          assertThat(row.next()).isTrue();
          assertThat(row.getInt(1)).isEqualTo(1);
        }
        try (var sql = db.createStatement(); var row = sql.executeQuery("SELECT COUNT(*) FROM users")) {
          assertThat(row.next()).isTrue();
          assertThat(row.getInt(1)).isEqualTo(1);
        }
      }
    }
  }

  private static int run(String script) throws Exception {
    // Retain only exit status, never stdout/stderr or database contents.
    return postgres.execInContainer("psql", "--username", postgres.getUsername(), "--dbname",
      postgres.getDatabaseName(), "--set", "ON_ERROR_STOP=1", "--command", script).getExitCode();
  }

  private static void seed(java.sql.Connection db, UUID owner) throws Exception {
    try (var sql = db.prepareStatement(
      "INSERT INTO auth_sessions (id,user_id,token_digest,created_at,expires_at) VALUES (?,?,?,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP + INTERVAL '1 hour')")) {
      sql.setObject(1, UUID.randomUUID());
      sql.setObject(2, owner);
      sql.setString(3, SessionTokenDigest.digest(UUID.randomUUID().toString()));
      sql.executeUpdate();
    }
  }
}
