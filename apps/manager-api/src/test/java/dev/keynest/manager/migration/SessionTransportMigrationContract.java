package dev.keynest.manager.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;

/** Isolated V9 upgrade contract shared by the development and production database dialects. */
abstract class SessionTransportMigrationContract {
  abstract String url();
  abstract String username();
  abstract String password();

  @Test
  void populatedV9UpgradeRetainsSessionAuthorityAndConstrainsTheReservedNamespace() throws Exception {
    var latest = Flyway.configure().dataSource(url(), username(), password()).cleanDisabled(false).load();
    latest.clean();
    Flyway.configure().dataSource(url(), username(), password()).target("9").load().migrate();
    UUID owner = UUID.randomUUID(), session = UUID.randomUUID();
    String digest = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
      .digest(UUID.randomUUID().toString().getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC).withNano(0), expires = now.plusHours(4);
    try (var db = DriverManager.getConnection(url(), username(), password())) {
      try (var sql = db.prepareStatement("""
        INSERT INTO users (id,email,password_hash,created_at,legacy_access_granted) VALUES (?,?,?,?,TRUE)
        """)) {
        sql.setObject(1, owner);
        sql.setString(2, "upgrade@example.invalid");
        sql.setString(3, "synthetic-upgrade-hash");
        sql.setObject(4, now);
        sql.executeUpdate();
      }
      try (var sql = db.prepareStatement("""
        INSERT INTO auth_sessions (id,user_id,token_digest,created_at,expires_at) VALUES (?,?,?,?,?)
        """)) {
        sql.setObject(1, session);
        sql.setObject(2, owner);
        sql.setString(3, digest);
        sql.setObject(4, now);
        sql.setObject(5, expires);
        sql.executeUpdate();
      }
      assertThat(latest.migrate().migrationsExecuted).isEqualTo(16);
      latest.validate();
      try (var sql = db.createStatement(); var row = sql.executeQuery("SELECT * FROM auth_sessions")) {
        assertThat(row.next()).isTrue();
        assertThat(row.getObject("id", UUID.class)).isEqualTo(session);
        assertThat(row.getObject("user_id", UUID.class)).isEqualTo(owner);
        assertThat(row.getString("token_digest").equals(digest)).as("digest unchanged").isTrue();
        assertThat(row.getObject("created_at", OffsetDateTime.class)).isEqualTo(now);
        assertThat(row.getObject("expires_at", OffsetDateTime.class)).isEqualTo(expires);
        assertThat(row.getString("transport_kind")).isEqualTo("BEARER");
        assertThat(row.next()).isFalse();
      }
      try (var sql = db.createStatement()) {
        assertThatThrownBy(() -> sql.executeUpdate("UPDATE auth_sessions SET transport_kind = NULL"))
          .isInstanceOf(SQLException.class);
        assertThatThrownBy(() -> sql.executeUpdate("UPDATE auth_sessions SET transport_kind = 'UNKNOWN'"))
          .isInstanceOf(SQLException.class);
        assertThat(sql.executeUpdate("UPDATE auth_sessions SET transport_kind = 'BROWSER_COOKIE'")).isEqualTo(1);
      }
      // The default is safe for retained bearer-only writers, but never changes an explicitly reserved row.
      try (var sql = db.prepareStatement("""
        INSERT INTO auth_sessions (id,user_id,token_digest,created_at,expires_at) VALUES (?,?,?,?,?)
        """)) {
        sql.setObject(1, UUID.randomUUID());
        sql.setObject(2, owner);
        sql.setString(3, "0".repeat(64));
        sql.setObject(4, now);
        sql.setObject(5, expires);
        sql.executeUpdate();
      }
      try (var sql = db.createStatement(); var row = sql.executeQuery("""
        SELECT COUNT(*) FROM auth_sessions WHERE transport_kind = 'BEARER'
        """)) {
        assertThat(row.next()).isTrue();
        assertThat(row.getInt(1)).isEqualTo(1);
      }
    }
    assertThat(latest.migrate().migrationsExecuted).isZero();
  }
}
