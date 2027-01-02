package dev.keynest.manager.migration;

import dev.keynest.manager.auth.SessionTokenDigest;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.UUID;

/**
 * Synthetic rows for the operator steps that turn off a lost second factor (ADR-0029 §5). Every value is random and
 * disposable; nothing here is a usable secret.
 */
final class SecondFactorRecoveryFixture {
  private static final SecureRandom RANDOM = new SecureRandom();

  private SecondFactorRecoveryFixture() {
  }

  static String script(String resource) throws Exception {
    try (var input = SecondFactorRecoveryFixture.class.getResourceAsStream(resource)) {
      if (input == null)
        throw new IllegalStateException("recovery resource missing");
      return new String(input.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  /** An owner with a sign-in address and, when asked, an active second factor, codes, a challenge and two sessions. */
  static UUID owner(Connection db, String email, boolean secondFactor) throws SQLException {
    UUID owner = UUID.randomUUID();
    try (var sql = db.prepareStatement(
      "INSERT INTO users (id,email,password_hash,created_at,legacy_access_granted) VALUES (?,?,?,CURRENT_TIMESTAMP,TRUE)")) {
      sql.setObject(1, owner);
      sql.setString(2, email);
      sql.setString(3, "synthetic-unused-hash");
      sql.executeUpdate();
    }
    if (secondFactor) {
      try (var sql = db.prepareStatement("INSERT INTO account_second_factor (owner_id,state,sealed_secret,row_version,"
        + "created_at,confirmed_at) VALUES (?,'active',?,1,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)")) {
        sql.setObject(1, owner);
        sql.setBytes(2, bytes(64));
        sql.executeUpdate();
      }
      for (int code = 0; code < 3; code++) {
        try (var sql = db.prepareStatement("INSERT INTO account_recovery_codes (owner_id,code_digest) VALUES (?,?)")) {
          sql.setObject(1, owner);
          sql.setBytes(2, bytes(32));
          sql.executeUpdate();
        }
      }
      try (var sql = db.prepareStatement("INSERT INTO second_factor_challenges (challenge_digest,owner_id,transport,"
        + "password_digest,attempts_left,expires_at) VALUES (?,?,'BROWSER_COOKIE',?,5,CURRENT_TIMESTAMP + INTERVAL '5' MINUTE)")) {
        sql.setBytes(1, bytes(32));
        sql.setObject(2, owner);
        sql.setBytes(3, bytes(32));
        sql.executeUpdate();
      }
      // ADR-0034: a passkey and a passkey challenge, which go with the second factor.
      try (var sql = db.prepareStatement("INSERT INTO account_passkeys (id,owner_id,credential_id,public_key,algorithm,"
        + "sign_count,backup_eligible,backed_up,uv_initialized,name,created_at) VALUES (?,?,?,?,-7,0,FALSE,FALSE,TRUE,"
        + "'Synthetic key',CURRENT_TIMESTAMP)")) {
        sql.setObject(1, UUID.randomUUID());
        sql.setObject(2, owner);
        sql.setBytes(3, bytes(16));
        sql.setBytes(4, bytes(77));
        sql.executeUpdate();
      }
      try (var sql = db.prepareStatement("INSERT INTO passkey_ceremonies (challenge_digest,owner_id,purpose,bound_to,"
        + "password_digest,expires_at) VALUES (?,?,'UNLOCK',?,?,CURRENT_TIMESTAMP + INTERVAL '5' MINUTE)")) {
        sql.setBytes(1, bytes(32));
        sql.setObject(2, owner);
        sql.setBytes(3, bytes(32));
        sql.setBytes(4, bytes(32));
        sql.executeUpdate();
      }
    }
    if (secondFactor) {
      // ADR-0041: a saved AI provider key, which goes with the second factor.
      try (var sql = db.prepareStatement("INSERT INTO account_ai_keys (owner_id,provider_id,key_id,sealed_key,"
        + "row_version,second_factor_confirmed_at,saved_at) VALUES (?,'gemini',?,?,1,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)")) {
        sql.setObject(1, owner);
        sql.setObject(2, UUID.randomUUID());
        sql.setBytes(3, bytes(64));
        sql.executeUpdate();
      }
    }
    // ADR-0043: a run token, which ends with the owner's sessions, whether two-step sign-in is on or not.
    try (var sql = db.prepareStatement("INSERT INTO run_tokens (token_id,owner_id,token_digest,sealed_details,"
      + "row_version,created_at,expires_at,uses) VALUES (?,?,?,?,1,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP + INTERVAL '1' DAY,0)")) {
      sql.setObject(1, UUID.randomUUID());
      sql.setObject(2, owner);
      sql.setBytes(3, bytes(32));
      sql.setBytes(4, bytes(64));
      sql.executeUpdate();
    }
    // ADR-0047: a helper with its session, an agent that may ask for runs, and one approved and one ended run. Only the
    // helper's name and the ended run stay.
    UUID helper = UUID.randomUUID();
    UUID agent = UUID.randomUUID();
    for (String insert : new String[]{
      "INSERT INTO agent_helpers (owner_id,id,sealed_details,row_version,created_at) VALUES (?,?,?,1,CURRENT_TIMESTAMP)",
      "INSERT INTO agent_helper_sessions (owner_id,helper_id,digest,sealed_details,kind,row_version,started_at,expires_at) "
        + "VALUES (?,?,?,?,'SESSION',1,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP + INTERVAL '1' HOUR)",
      "INSERT INTO agent_connections (owner_id,id,token_digest,client_id,name,scope,resource,return_address,approved_at,"
        + "expires_at,code_expires_at,exchanged_at) VALUES (?,?,?,'c','n','s','r','a',CURRENT_TIMESTAMP,"
        + "CURRENT_TIMESTAMP + INTERVAL '1' DAY,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)",
      "INSERT INTO agent_ask_permissions (owner_id,connection_id,sealed_details,row_version,allowed_at,expires_at) "
        + "VALUES (?,?,?,1,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP + INTERVAL '1' DAY)",
      "INSERT INTO agent_runs (owner_id,connection_id,sealed_details,id,helper_id,task_id,state,row_version,asked_at,"
        + "ends_at,approved_at) VALUES (?,?,?,RANDOM_ID,RANDOM_ID,RANDOM_ID,'APPROVED',1,CURRENT_TIMESTAMP,"
        + "CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)",
      "INSERT INTO agent_runs (owner_id,connection_id,sealed_details,id,helper_id,task_id,state,row_version,asked_at,"
        + "ended_at) VALUES (?,?,?,RANDOM_ID,RANDOM_ID,RANDOM_ID,'DECLINED',1,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)"})
      try (var sql = db.prepareStatement(insert.replace("RANDOM_ID", "'" + UUID.randomUUID() + "'"))) {
        sql.setObject(1, owner);
        sql.setObject(2, insert.contains("INTO agent_helper") ? helper : agent);
        sql.setBytes(3, bytes(32));
        if (sql.getParameterMetaData().getParameterCount() > 3)
          sql.setBytes(4, bytes(64));
        sql.executeUpdate();
      }
    for (String transport : new String[]{"BEARER", "BROWSER_COOKIE"}) {
      String digest = SessionTokenDigest.digest(UUID.randomUUID().toString());
      try (var sql = db.prepareStatement("INSERT INTO auth_sessions (id,user_id,token_digest,created_at,expires_at,"
        + "transport_kind) VALUES (?,?,?,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP + INTERVAL '1' HOUR,?)")) {
        sql.setObject(1, UUID.randomUUID());
        sql.setObject(2, owner);
        sql.setString(3, digest);
        sql.setString(4, transport);
        sql.executeUpdate();
      }
      if (transport.equals("BROWSER_COOKIE")) {
        try (var sql = db.prepareStatement("INSERT INTO browser_csrf_sessions (session_digest,csrf_value,created_at,"
          + "expires_at) VALUES (?,?,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP + INTERVAL '1' HOUR)")) {
          sql.setString(1, digest);
          sql.setString(2, csrfMarker(owner));
          sql.executeUpdate();
        }
        if (secondFactor) {
          try (var sql = db.prepareStatement("INSERT INTO browser_session_ai_confirmations (session_digest,owner_id,"
            + "confirmed_at,uses_left) VALUES (?,?,CURRENT_TIMESTAMP,50)")) {
            sql.setString(1, digest);
            sql.setObject(2, owner);
            sql.executeUpdate();
          }
        }
      }
    }
    return owner;
  }

  /**
   * Rows that belong to the owner: second factor, recovery codes, challenges, sessions, browser CSRF bindings, passkeys,
   * passkey challenges, saved AI provider keys and their confirmations, run tokens, helpers, helper sessions,
   * agents that may ask, and open and ended agent runs.
   */
  static int[] rows(Connection db, UUID owner) throws SQLException {
    return new int[]{count(db, "SELECT COUNT(*) FROM account_second_factor WHERE owner_id = ?", owner),
      count(db, "SELECT COUNT(*) FROM account_recovery_codes WHERE owner_id = ?", owner),
      count(db, "SELECT COUNT(*) FROM second_factor_challenges WHERE owner_id = ?", owner),
      count(db, "SELECT COUNT(*) FROM auth_sessions WHERE user_id = ?", owner),
      count(db, "SELECT COUNT(*) FROM browser_csrf_sessions WHERE csrf_value = ?", csrfMarker(owner)),
      count(db, "SELECT COUNT(*) FROM account_passkeys WHERE owner_id = ?", owner),
      count(db, "SELECT COUNT(*) FROM passkey_ceremonies WHERE owner_id = ?", owner),
      count(db, "SELECT COUNT(*) FROM account_ai_keys WHERE owner_id = ?", owner),
      count(db, "SELECT COUNT(*) FROM browser_session_ai_confirmations WHERE owner_id = ?", owner),
      count(db, "SELECT COUNT(*) FROM run_tokens WHERE owner_id = ?", owner),
      count(db, "SELECT COUNT(*) FROM agent_helpers WHERE owner_id = ?", owner),
      count(db, "SELECT COUNT(*) FROM agent_helper_sessions WHERE owner_id = ?", owner),
      count(db, "SELECT COUNT(*) FROM agent_ask_permissions WHERE owner_id = ?", owner),
      count(db, "SELECT COUNT(*) FROM agent_runs WHERE ended_at IS NULL AND owner_id = ?", owner),
      count(db, "SELECT COUNT(*) FROM agent_runs WHERE ended_at IS NOT NULL AND owner_id = ?", owner)};
  }

  /** Marks the owner's CSRF binding without a join through auth_sessions, so the count shows whether the cascade ran. */
  private static String csrfMarker(UUID owner) {
    return "synthetic-csrf-" + owner;
  }

  static int[] seeded() {
    return new int[]{1, 3, 1, 2, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1};
  }

  static int[] removed() {
    return new int[]{0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1, 0, 0, 0, 1};
  }

  static int users(Connection db) throws SQLException {
    try (var sql = db.createStatement(); var row = sql.executeQuery("SELECT COUNT(*) FROM users")) {
      row.next();
      return row.getInt(1);
    }
  }

  private static int count(Connection db, String query, Object owner) throws SQLException {
    try (var sql = db.prepareStatement(query)) {
      sql.setObject(1, owner);
      try (var row = sql.executeQuery()) {
        row.next();
        return row.getInt(1);
      }
    }
  }

  private static byte[] bytes(int length) {
    byte[] value = new byte[length];
    RANDOM.nextBytes(value);
    return value;
  }
}
