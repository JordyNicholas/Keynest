package dev.keynest.manager.auth;

import static org.assertj.core.api.Assertions.assertThat;

import dev.keynest.manager.testing.TestAccounts;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * #461: with browser sessions disabled, startup revokes every browser session (CSRF bindings by cascade) and every
 * bootstrap binding, keeps bearer sessions and admission quota history, and logs counts only. A database of its own
 * keeps the counts exact.
 */
@SpringBootTest(properties = {"keynest.rate-limit.enabled=false",
  "spring.datasource.url=jdbc:h2:mem:browser-rollback;MODE=PostgreSQL;DB_CLOSE_DELAY=-1"})
class BrowserSessionRollbackRevocationTest {
  @Autowired
  TestAccounts accounts;
  @Autowired
  AuthService auth;
  @Autowired
  JdbcTemplate jdbc;
  @Autowired
  ApplicationContext context;

  private static String digest(char fill) {
    return String.valueOf(fill).repeat(64);
  }

  private void browserSession(UUID owner, String digest) {
    Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
    jdbc.update(
      "INSERT INTO auth_sessions (id, user_id, token_digest, expires_at, created_at, transport_kind) "
        + "VALUES (?, ?, ?, ?, ?, 'BROWSER_COOKIE')",
      UUID.randomUUID(), owner, digest, Timestamp.from(now.plus(1, ChronoUnit.HOURS)), Timestamp.from(now));
    jdbc.update(
      "INSERT INTO browser_csrf_sessions (session_digest, csrf_value, created_at, expires_at) "
        + "VALUES (?, 'synthetic-masked-value', ?, ?)",
      digest, Timestamp.from(now), Timestamp.from(now.plus(1, ChronoUnit.HOURS)));
  }

  private long count(String sql) {
    return jdbc.queryForObject(sql, Long.class);
  }

  @Test
  void aFlagOffStartRevokesEveryBrowserSessionAndKeepsBearersAndQuotaHistory() throws Exception {
    var account = accounts.register("rollback-" + UUID.randomUUID() + "@example.invalid",
      "Synthetic master passphrase!42");
    UUID owner = auth.requireUser("Bearer " + account.token()).getId();
    browserSession(owner, digest('a'));
    browserSession(owner, digest('b'));
    Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
    jdbc.update(
      "INSERT INTO browser_csrf_bootstraps (binding_digest, csrf_value, created_at, expires_at) "
        + "VALUES (?, 'synthetic-masked-value', ?, ?)",
      digest('c'), Timestamp.from(now), Timestamp.from(now.plus(5, ChronoUnit.MINUTES)));
    jdbc.update("INSERT INTO browser_csrf_clients (client_key, touched_at) VALUES (?, ?)", digest('d'),
      Timestamp.from(now));
    jdbc.update("INSERT INTO browser_csrf_admissions (id, client_key, accepted_at) VALUES (?, ?, ?)", UUID.randomUUID(),
      digest('d'), Timestamp.from(now));
    long bearers = count("SELECT COUNT(*) FROM auth_sessions WHERE transport_kind = 'BEARER'");
    assertThat(bearers).isPositive();

    // The same step a flag-off start runs before the web server accepts requests.
    context.getBean(BrowserSessionRollbackRevocation.class).afterPropertiesSet();

    assertThat(count("SELECT COUNT(*) FROM auth_sessions WHERE transport_kind = 'BROWSER_COOKIE'")).isZero();
    assertThat(count("SELECT COUNT(*) FROM browser_csrf_sessions")).isZero();
    assertThat(count("SELECT COUNT(*) FROM browser_csrf_bootstraps")).isZero();
    assertThat(count("SELECT COUNT(*) FROM auth_sessions WHERE transport_kind = 'BEARER'")).isEqualTo(bearers);
    assertThat(count("SELECT COUNT(*) FROM browser_csrf_admissions")).isEqualTo(1);
    assertThat(count("SELECT COUNT(*) FROM browser_csrf_clients")).isEqualTo(1);
    // The bearer still works.
    assertThat(auth.requireUser("Bearer " + account.token()).getId()).isEqualTo(owner);

    // Idempotent: a second start with nothing to revoke changes nothing.
    context.getBean(BrowserSessionRollbackRevocation.class).afterPropertiesSet();
    assertThat(count("SELECT COUNT(*) FROM auth_sessions WHERE transport_kind = 'BEARER'")).isEqualTo(bearers);
  }

  @Test
  void itExistsOnlyWhileTheFlagIsOff() {
    var condition = BrowserSessionRollbackRevocation.class.getAnnotation(ConditionalOnProperty.class);
    assertThat(condition.name()).containsExactly("keynest.browser-session.enabled");
    assertThat(condition.havingValue()).isEqualTo("false");
    assertThat(condition.matchIfMissing()).isTrue();
    assertThat(context.getBeanNamesForType(BrowserSessionRollbackRevocation.class)).hasSize(1);
  }
}
