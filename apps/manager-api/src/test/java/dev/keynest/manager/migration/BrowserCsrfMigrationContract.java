package dev.keynest.manager.migration;

import static org.assertj.core.api.Assertions.assertThat;

import dev.keynest.manager.auth.SessionTokenDigest;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;

/** Populated V10 upgrade and additive-state constraints on both supported database dialects. */
abstract class BrowserCsrfMigrationContract {
  abstract String url();
  abstract String username();
  abstract String password();

  @Test
  void upgradePreservesBearerMetadataAndAddsOnlyEmptyConstrainedState() throws Exception {
    var latest = Flyway.configure().dataSource(url(), username(), password()).cleanDisabled(false).load();
    latest.clean();
    Flyway.configure().dataSource(url(), username(), password()).target("10").load().migrate();
    UUID owner = UUID.randomUUID(), session = UUID.randomUUID();
    String digest = SessionTokenDigest.digest(UUID.randomUUID().toString());
    OffsetDateTime created = OffsetDateTime.now(ZoneOffset.UTC).withNano(0), expires = created.plusHours(1);
    try (var db = DriverManager.getConnection(url(), username(), password())) {
      try (var sql = db.prepareStatement(
        "INSERT INTO users (id,email,password_hash,created_at,legacy_access_granted) VALUES (?,?,?,?,TRUE)")) {
        sql.setObject(1, owner);
        sql.setString(2, "upgrade@example.invalid");
        sql.setString(3, "synthetic-unused-hash");
        sql.setObject(4, created);
        sql.executeUpdate();
      }
      try (var sql = db.prepareStatement(
        "INSERT INTO auth_sessions (id,user_id,token_digest,created_at,expires_at) VALUES (?,?,?,?,?)")) {
        sql.setObject(1, session);
        sql.setObject(2, owner);
        sql.setString(3, digest);
        sql.setObject(4, created);
        sql.setObject(5, expires);
        sql.executeUpdate();
      }
      assertThat(latest.migrate().migrationsExecuted).isEqualTo(15);
      latest.validate();
      try (var sql = db.createStatement(); var row = sql.executeQuery("SELECT * FROM auth_sessions")) {
        assertThat(row.next()).isTrue();
        assertThat(row.getObject("id", UUID.class)).isEqualTo(session);
        assertThat(row.getObject("user_id", UUID.class)).isEqualTo(owner);
        assertThat(row.getString("token_digest").equals(digest)).isTrue();
        assertThat(row.getString("transport_kind")).isEqualTo("BEARER");
        assertThat(row.getObject("created_at", OffsetDateTime.class)).isEqualTo(created);
        assertThat(row.getObject("expires_at", OffsetDateTime.class)).isEqualTo(expires);
        assertThat(row.next()).isFalse();
      }
      for (String table : new String[]{"browser_csrf_clients", "browser_csrf_admissions", "browser_csrf_bootstraps",
        "browser_csrf_sessions"}) {
        try (var sql = db.createStatement(); var row = sql.executeQuery("SELECT COUNT(*) FROM " + table)) {
          assertThat(row.next()).isTrue();
          assertThat(row.getInt(1)).isZero();
        }
      }
      // Expected constraint failures must not put a failing nonce-bearing row in the disposable server log.
      // These settings affect this test connection only; production logging is unchanged.
      if (db.getMetaData().getDatabaseProductName().equals("PostgreSQL")) {
        try (var settings = db.createStatement()) {
          settings.execute("SET log_min_messages = PANIC");
          settings.execute("SET log_min_error_statement = PANIC");
        }
      }
      String csrf = UUID.randomUUID().toString();
      try (var sql = db.prepareStatement(
        "INSERT INTO browser_csrf_bootstraps (binding_digest,csrf_value,created_at,expires_at) VALUES (?,?,?,?)")) {
        sql.setString(1, digest);
        sql.setString(2, csrf);
        sql.setObject(3, created);
        sql.setObject(4, expires);
        assertThat(sql.executeUpdate()).isEqualTo(1);
      }
      try (var sql = db.createStatement()) {
        assertThat(rejected(() -> sql.executeUpdate("UPDATE browser_csrf_bootstraps SET csrf_value = ''"))).isTrue();
        assertThat(rejected(() -> sql.executeUpdate("UPDATE browser_csrf_bootstraps SET csrf_value = NULL"))).isTrue();
        assertThat(rejected(() -> sql.executeUpdate("UPDATE browser_csrf_bootstraps SET expires_at = created_at")))
          .isTrue();
        assertThat(rejected(() -> sql.executeUpdate("INSERT INTO browser_csrf_gate (id) VALUES (2)"))).isTrue();
      }
      try (var sql = db.prepareStatement(
        "INSERT INTO browser_csrf_sessions (session_digest,csrf_value,created_at,expires_at) VALUES (?,?,?,?)")) {
        sql.setString(1, SessionTokenDigest.digest(UUID.randomUUID().toString()));
        sql.setString(2, csrf);
        sql.setObject(3, created);
        sql.setObject(4, expires);
        assertThat(rejected(sql::executeUpdate)).isTrue();
        // Direct SQL characterizes referential integrity only; the application port separately rejects BEARER binding.
        sql.setString(1, digest);
        assertThat(sql.executeUpdate()).isEqualTo(1);
      }
      try (var sql = db.createStatement()) {
        assertThat(sql.executeUpdate("DELETE FROM auth_sessions")).isEqualTo(1);
        try (var rows = sql.executeQuery("SELECT COUNT(*) FROM browser_csrf_sessions")) {
          assertThat(rows.next()).isTrue();
          assertThat(rows.getInt(1)).isZero();
        }
        try (var rows = sql.executeQuery("SELECT COUNT(*) FROM users")) {
          assertThat(rows.next()).isTrue();
          assertThat(rows.getInt(1)).isEqualTo(1);
        }
      }
    }
    assertThat(latest.migrate().migrationsExecuted).isZero();
  }

  private static boolean rejected(SqlAction action) {
    try {
      action.run();
      return false;
    } catch (SQLException expected) {
      return true;
    }
  }
  @FunctionalInterface
  private interface SqlAction {
    int run() throws SQLException;
  }
}
