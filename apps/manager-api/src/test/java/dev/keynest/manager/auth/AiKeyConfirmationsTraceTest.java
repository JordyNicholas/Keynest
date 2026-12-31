package dev.keynest.manager.auth;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.logging.LogLevel;
import org.springframework.boot.logging.LoggingSystem;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.Clock;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** ADR-0041 §5: Spring JDBC parameter logging at TRACE prints no session digest from the confirmation's statements. */
@ExtendWith(OutputCaptureExtension.class)
class AiKeyConfirmationsTraceTest {
  @Test
  void everyStatementKeepsTheSessionDigestsOutOfParameterTracing(CapturedOutput output) {
    var source = new DriverManagerDataSource(
      "jdbc:h2:mem:ai-confirmations-trace-" + UUID.randomUUID() + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1", "sa", "");
    Flyway.configure().dataSource(source).load().migrate();
    var jdbc = new JdbcTemplate(source);
    UUID owner = UUID.randomUUID();
    jdbc.update("INSERT INTO users (id, email, password_hash, created_at, legacy_access_granted) "
      + "VALUES (?, 'trace@example.invalid', 'synthetic', CURRENT_TIMESTAMP, TRUE)", owner);
    String before = SessionTokenDigest.digest(UUID.randomUUID().toString());
    String after = SessionTokenDigest.digest(UUID.randomUUID().toString());
    for (String digest : new String[]{before, after})
      jdbc.update(
        "INSERT INTO auth_sessions (id, user_id, token_digest, created_at, expires_at, transport_kind) "
          + "VALUES (?, ?, ?, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP + INTERVAL '1' HOUR, 'BROWSER_COOKIE')",
        UUID.randomUUID(), owner, digest);
    var confirmations = new AiKeyConfirmations(jdbc, Clock.systemUTC());
    var logging = LoggingSystem.get(getClass().getClassLoader());
    logging.setLogLevel("org.springframework.jdbc", LogLevel.TRACE);
    try {
      var old = session(owner, before);
      var next = session(owner, after);
      assertThat(confirmations.lockSession(old)).isPresent();
      confirmations.confirm(old, after, true);
      assertThat(confirmations.maySave(next)).isTrue();
      assertThat(confirmations.countUse(next)).isTrue();
      assertThat(confirmations.find(next).orElseThrow().usesLeft()).isEqualTo(AiKeyConfirmations.USES - 1);
      // A control: the same logger does print a value passed the usual way.
      jdbc.queryForList("SELECT 1 FROM users WHERE email = ?", "control-value");
    } finally {
      logging.setLogLevel("org.springframework.jdbc", null);
    }
    assertThat(output.getAll()).as("parameter tracing ran").contains("control-value");
    assertThat(output.getAll().contains(before) || output.getAll().contains(after)).as("a digest in the log").isFalse();
  }

  private static AuthenticatedSession session(UUID owner, String digest) {
    return new AuthenticatedSession(owner, digest, Instant.now().plusSeconds(3600), SessionTransport.BROWSER_COOKIE);
  }
}
