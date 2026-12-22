package dev.keynest.manager.migration;

import static org.assertj.core.api.Assertions.assertThat;

import dev.keynest.manager.auth.SessionTokenDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;

/** Populated V11 proof/job upgrade and strict purpose/transport constraints on both dialects. */
abstract class VerificationTransportMigrationContract {
  abstract String url();
  abstract String username();
  abstract String password();

  @Test
  void upgradeExplicitlyLabelsOldOwnerProofsBearerAndPreservesTheirStateAndQuotas() throws Exception {
    // Migration connections close before verification writes; do not keep an H2 DDL session alive.
    var latest = Flyway.configure().dataSource(url(), username(), password()).cleanDisabled(false).load();
    latest.clean();
    Flyway.configure().dataSource(url(), username(), password()).target("11").load().migrate();
    try (var db = DriverManager.getConnection(url(), username(), password())) {
      OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC).withNano(0);
      UUID owner = seedOwner(db, now);
      String first = seed(db, owner, now, true, false);
      seed(db, seedOwner(db, now), now, true, true);
      seed(db, owner, now, false, true);
      try (var sql = db.prepareStatement(
        "INSERT INTO verification_admissions (id,recipient_key,accepted_at) SELECT ?,recipient_key,created_at FROM verification_challenges ORDER BY id LIMIT 1")) {
        sql.setObject(1, UUID.randomUUID());
        sql.executeUpdate();
      }
      String challengeQuery = "SELECT id,recipient_key,delivery_address,purpose,owner_id,session_digest,created_at,intent_expires_at,token_digest,token_expires_at FROM verification_challenges ORDER BY id";
      String jobQuery = "SELECT challenge_id,status,outcome,claim_id,claim_until,created_at FROM verification_delivery_jobs ORDER BY challenge_id";
      var challenges = snapshot(db, challengeQuery);
      var jobs = snapshot(db, jobQuery);
      // V28 (ADR-0033 §2) caps the expiry of browser sessions issued before it; everything else stays as it was.
      String sessionQuery = "SELECT " + String.join(",", columns(db, "SELECT * FROM auth_sessions").stream()
        .filter(column -> !column.equalsIgnoreCase("expires_at")).toList()) + " FROM auth_sessions ORDER BY id";
      String expiryQuery = "SELECT expires_at FROM auth_sessions WHERE transport_kind = 'BEARER' ORDER BY id";
      var sessions = snapshot(db, sessionQuery);
      var bearerExpiry = snapshot(db, expiryQuery);
      // The columns the account rows have before the upgrade; later migrations may add columns with defaults (V25).
      String accountQuery = "SELECT " + String.join(",", columns(db, "SELECT * FROM users"))
        + " FROM users ORDER BY id";
      var accounts = snapshot(db, accountQuery);
      var quotas = snapshot(db, "SELECT * FROM verification_admissions ORDER BY id");
      assertThat(latest.migrate().migrationsExecuted).isEqualTo(20);
      latest.validate();
      assertThat(snapshot(db, challengeQuery).equals(challenges)).isTrue();
      assertThat(snapshot(db, jobQuery).equals(jobs)).isTrue();
      assertThat(snapshot(db, sessionQuery).equals(sessions)).isTrue();
      assertThat(snapshot(db, expiryQuery).equals(bearerExpiry)).isTrue();
      try (var sql = db.createStatement();
        var row = sql.executeQuery("SELECT COUNT(*) FROM auth_sessions WHERE transport_kind = 'BROWSER_COOKIE'"
          + " AND expires_at <= CURRENT_TIMESTAMP + INTERVAL '30' MINUTE")) {
        assertThat(row.next()).isTrue();
        assertThat(row.getInt(1)).isEqualTo(1);
      }
      assertThat(snapshot(db, accountQuery).equals(accounts)).isTrue();
      assertThat(snapshot(db, "SELECT * FROM verification_admissions ORDER BY id").equals(quotas)).isTrue();
      var source = new org.springframework.jdbc.datasource.DriverManagerDataSource(url(), username(), password());
      var state = new dev.keynest.manager.auth.verification.VerificationStore(source,
        new org.springframework.jdbc.datasource.DataSourceTransactionManager(source),
        java.time.Clock.fixed(now.plusSeconds(30).toInstant(), ZoneOffset.UTC));
      // After the retained claim leases expire, the queued bearer proof remains usable; no provider/SMTP is contacted.
      try (var delivery = state.claimNext().orElseThrow()) {
        assertThat(delivery.request().owner().transport() == dev.keynest.manager.auth.SessionTransport.BEARER).isTrue();
        assertThat(state.canDeliver(delivery)).isTrue();
      }
      try (var sql = db.createStatement()) {
        try (var row = sql.executeQuery(
          "SELECT COUNT(*) FROM verification_challenges WHERE purpose = 'EXISTING_OWNER' AND session_transport = 'BEARER'")) {
          assertThat(row.next()).isTrue();
          assertThat(row.getInt(1)).isEqualTo(2);
        }
        try (var row = sql.executeQuery(
          "SELECT COUNT(*) FROM verification_challenges WHERE purpose = 'NEW_ACCOUNT' AND session_transport IS NULL")) {
          assertThat(row.next()).isTrue();
          assertThat(row.getInt(1)).isEqualTo(1);
        }
        // Expected constraint failures must not log a full metadata-bearing test row on PostgreSQL.
        if (db.getMetaData().getDatabaseProductName().equals("PostgreSQL")) {
          sql.execute("SET log_min_messages = PANIC");
          sql.execute("SET log_min_error_statement = PANIC");
        }
        assertThat(rejected(() -> sql.executeUpdate(
          "UPDATE verification_challenges SET session_transport = NULL WHERE purpose = 'EXISTING_OWNER'"))).isTrue();
        assertThat(rejected(() -> sql.executeUpdate(
          "UPDATE verification_challenges SET session_transport = 'UNKNOWN' WHERE purpose = 'EXISTING_OWNER'")))
          .isTrue();
        assertThat(rejected(() -> sql.executeUpdate(
          "UPDATE verification_challenges SET session_transport = 'BEARER' WHERE purpose = 'NEW_ACCOUNT'"))).isTrue();
        assertThat(sql.executeUpdate(
          "UPDATE verification_challenges SET session_transport = 'BROWSER_COOKIE' WHERE purpose = 'EXISTING_OWNER'"))
          .isEqualTo(2);
        // Label validity alone never establishes parent authority; the shared-store contract checks that join.
      }
      // Old owner-proof writers omitting the new field must refuse rather than silently infer a transport.
      try (var sql = db.prepareStatement(
        "INSERT INTO verification_challenges (id,recipient_key,delivery_address,purpose,owner_id,session_digest,created_at,intent_expires_at) SELECT ?,recipient_key,delivery_address,'EXISTING_OWNER',?,?,created_at,intent_expires_at FROM verification_challenges WHERE purpose = 'NEW_ACCOUNT'")) {
        sql.setObject(1, UUID.randomUUID());
        sql.setObject(2, owner);
        sql.setString(3, first);
        assertThat(rejected(sql::executeUpdate)).isTrue();
      }
    }
    assertThat(latest.migrate().migrationsExecuted).isZero();
  }

  private static UUID seedOwner(Connection db, OffsetDateTime now) throws Exception {
    UUID owner = UUID.randomUUID();
    try (var sql = db.prepareStatement(
      "INSERT INTO users (id,email,password_hash,created_at,legacy_access_granted) VALUES (?,?,?,?,TRUE)")) {
      sql.setObject(1, owner);
      sql.setString(2, "upgrade-" + owner + "@example.invalid");
      sql.setString(3, "synthetic-unused-hash");
      sql.setObject(4, now);
      sql.executeUpdate();
    }
    return owner;
  }

  private static String seed(Connection db, UUID owner, OffsetDateTime now, boolean bound, boolean claimed)
    throws Exception {
    UUID generation = UUID.randomUUID();
    String recipient = "proof-" + generation + "@example.invalid";
    if (bound)
      try (var sql = db.prepareStatement("SELECT email FROM users WHERE id = ?")) {
        sql.setObject(1, owner);
        try (var row = sql.executeQuery()) {
          if (!row.next())
            throw new IllegalStateException("Synthetic owner missing");
          recipient = row.getString(1);
        }
      }
    String digest = SessionTokenDigest.digest(UUID.randomUUID().toString());
    if (bound)
      try (var sql = db.prepareStatement(
        "INSERT INTO auth_sessions (id,user_id,token_digest,created_at,expires_at,transport_kind) VALUES (?,?,?,?,?,?)")) {
        sql.setObject(1, UUID.randomUUID());
        sql.setObject(2, owner);
        sql.setString(3, digest);
        sql.setObject(4, now);
        sql.setObject(5, now.plusHours(1));
        // A pre-V12 cookie-labelled parent must still NOT promote an old challenge to cookie provenance.
        sql.setString(6, claimed ? "BROWSER_COOKIE" : "BEARER");
        sql.executeUpdate();
      }
    try (var sql = db.prepareStatement("INSERT INTO verification_recipients (recipient_key,created_at) VALUES (?,?)")) {
      sql.setString(1, recipient);
      sql.setObject(2, now);
      sql.executeUpdate();
    }
    try (var sql = db.prepareStatement(
      "INSERT INTO verification_challenges (id,recipient_key,delivery_address,purpose,owner_id,session_digest,created_at,intent_expires_at,token_digest,token_expires_at) VALUES (?,?,?,?,?,?,?,?,?,?)")) {
      sql.setObject(1, generation);
      sql.setString(2, recipient);
      sql.setString(3, recipient);
      sql.setString(4, bound ? "EXISTING_OWNER" : "NEW_ACCOUNT");
      sql.setObject(5, bound ? owner : null);
      sql.setString(6, bound ? digest : null);
      sql.setObject(7, now);
      sql.setObject(8, now.plusMinutes(5));
      sql.setString(9, claimed ? SessionTokenDigest.digest(UUID.randomUUID().toString()) : null);
      sql.setObject(10, claimed ? now.plusMinutes(10) : null);
      sql.executeUpdate();
    }
    try (var sql = db.prepareStatement(
      "INSERT INTO verification_delivery_jobs (challenge_id,status,claim_id,claim_until,created_at) VALUES (?,?,?,?,?)")) {
      sql.setObject(1, generation);
      sql.setString(2, claimed ? "CLAIMED" : "QUEUED");
      sql.setObject(3, claimed ? UUID.randomUUID() : null);
      sql.setObject(4, claimed ? now.plusSeconds(30) : null);
      sql.setObject(5, now);
      sql.executeUpdate();
    }
    return digest;
  }

  private static List<String> columns(Connection db, String query) throws Exception {
    List<String> names = new ArrayList<>();
    try (var sql = db.createStatement(); var row = sql.executeQuery(query)) {
      for (int i = 1; i <= row.getMetaData().getColumnCount(); i++)
        names.add(row.getMetaData().getColumnName(i));
    }
    return names;
  }

  private static List<List<Object>> snapshot(Connection db, String query) throws Exception {
    List<List<Object>> rows = new ArrayList<>();
    try (var sql = db.createStatement(); var row = sql.executeQuery(query)) {
      while (row.next()) {
        List<Object> fields = new ArrayList<>();
        for (int i = 1; i <= row.getMetaData().getColumnCount(); i++)
          fields.add(row.getObject(i));
        rows.add(fields);
      }
    }
    return rows;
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
