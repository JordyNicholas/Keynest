package dev.keynest.manager.auth.secondfactor;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * ADR-0034 §6 and §9: the cleanup run removes expired passkey challenges, and passkeys whose owner no longer has
 * two-step sign-in on (a previous release turned it off and left them). A passkey of an owner with it on stays.
 */
@SpringBootTest(properties = {"spring.datasource.url=jdbc:h2:mem:passkey-maintenance;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
  "keynest.browser-session.enabled=true", "keynest.browser-session.origin=https://keynest.example"})
class PasskeyMaintenanceTest {
  @Autowired
  PasskeyStore store;
  @Autowired
  JdbcTemplate jdbc;

  @Test
  void removesOrphanedPasskeysAndExpiredChallengesOnly() {
    UUID kept = owner(true);
    UUID orphaned = owner(false);
    passkey(kept);
    passkey(orphaned);
    // Turned on again under a previous release after its passkey was added.
    UUID turnedOnAgain = owner(true);
    passkey(turnedOnAgain);
    jdbc.update("UPDATE account_second_factor SET confirmed_at = ? WHERE owner_id = ?",
      Instant.now().plusSeconds(5).atOffset(ZoneOffset.UTC), turnedOnAgain);
    Instant now = Instant.now();
    ceremony(kept, now.minusSeconds(1));
    ceremony(kept, now.plusSeconds(60));
    int removed = store.removeExpired(now);
    assertThat(removed).isEqualTo(3);
    assertThat(count("SELECT COUNT(*) FROM account_passkeys WHERE owner_id = ?", turnedOnAgain)).isZero();
    assertThat(count("SELECT COUNT(*) FROM account_passkeys WHERE owner_id = ?", kept)).isEqualTo(1);
    assertThat(count("SELECT COUNT(*) FROM account_passkeys WHERE owner_id = ?", orphaned)).isZero();
    assertThat(count("SELECT COUNT(*) FROM passkey_ceremonies WHERE owner_id = ?", kept)).isEqualTo(1);
  }

  private UUID owner(boolean secondFactor) {
    UUID id = UUID.randomUUID();
    jdbc.update("INSERT INTO users (id,email,password_hash,created_at,legacy_access_granted) VALUES (?,?,?,?,TRUE)", id,
      "maintenance-" + id + "@example.invalid", "synthetic-unused-hash", Instant.now().atOffset(ZoneOffset.UTC));
    if (secondFactor)
      jdbc
        .update("INSERT INTO account_second_factor (owner_id,state,sealed_secret,row_version,created_at,confirmed_at) "
          + "VALUES (?,'active',?,1,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)", id, new byte[64]);
    return id;
  }

  private void passkey(UUID owner) {
    byte[] credential = UUID.randomUUID().toString().getBytes(java.nio.charset.StandardCharsets.US_ASCII);
    jdbc.update("INSERT INTO account_passkeys (id,owner_id,credential_id,public_key,algorithm,sign_count,"
      + "backup_eligible,backed_up,uv_initialized,name,created_at) VALUES (?,?,?,?,-7,0,FALSE,FALSE,TRUE,'Key',"
      + "CURRENT_TIMESTAMP)", UUID.randomUUID(), owner, credential, new byte[77]);
  }

  private void ceremony(UUID owner, Instant expires) {
    byte[] digest = UUID.randomUUID().toString().getBytes(java.nio.charset.StandardCharsets.US_ASCII);
    jdbc
      .update("INSERT INTO passkey_ceremonies (challenge_digest,owner_id,purpose,bound_to,password_digest,expires_at) "
        + "VALUES (?,?,'UNLOCK',?,?,?)", digest, owner, new byte[32], new byte[32], expires.atOffset(ZoneOffset.UTC));
  }

  private int count(String sql, UUID owner) {
    return jdbc.queryForObject(sql, Integer.class, owner);
  }
}
