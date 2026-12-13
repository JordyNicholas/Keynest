package dev.keynest.manager.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.keynest.manager.ManagerApiApplication;
import dev.keynest.manager.testing.TestAccounts;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * #461: starting the API with browser sessions disabled revokes every browser session, with its CSRF binding and any
 * owner email-verification proof bound to it (by cascade), and every bootstrap binding, before the context is usable.
 * It keeps bearer sessions and admission quota history. Real API starts against one database of their own prove that
 * it runs at startup, not on demand.
 */
class BrowserSessionRollbackRevocationTest {
  private static final String DATABASE = "jdbc:h2:mem:browser-rollback-" + UUID.randomUUID()
    + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1";

  private static ConfigurableApplicationContext start(String... properties) {
    List<String> args = new ArrayList<>(
      List.of("--spring.datasource.url=" + DATABASE, "--server.port=0", "--keynest.rate-limit.enabled=false"));
    for (String property : properties)
      args.add("--" + property);
    // Command-line arguments outrank application.properties.
    return new SpringApplicationBuilder(ManagerApiApplication.class).run(args.toArray(String[]::new));
  }

  private static String digest(char fill) {
    return String.valueOf(fill).repeat(64);
  }

  private static long count(JdbcTemplate jdbc, String sql) {
    return jdbc.queryForObject(sql, Long.class);
  }

  private static void browserSession(JdbcTemplate jdbc, UUID owner, String digest, Instant now) {
    jdbc.update(
      "INSERT INTO auth_sessions (id, user_id, token_digest, expires_at, created_at, transport_kind) "
        + "VALUES (?, ?, ?, ?, ?, 'BROWSER_COOKIE')",
      UUID.randomUUID(), owner, digest, Timestamp.from(now.plus(1, ChronoUnit.HOURS)), Timestamp.from(now));
    jdbc.update(
      "INSERT INTO browser_csrf_sessions (session_digest, csrf_value, created_at, expires_at) "
        + "VALUES (?, 'synthetic-masked-value', ?, ?)",
      digest, Timestamp.from(now), Timestamp.from(now.plus(1, ChronoUnit.HOURS)));
  }

  @Test
  void aFlagOffStartRevokesBrowserStateBeforeTheContextIsUsable() {
    String email = "rollback-" + UUID.randomUUID() + "@example.invalid";
    String bearer;
    UUID owner;
    long bearers;
    // 1. A running installation with browser sessions on holds browser state.
    try (var enabled = start("keynest.browser-session.enabled=true",
      "keynest.browser-session.origin=https://keynest.example")) {
      assertThat(enabled.getBeanNamesForType(BrowserSessionRollbackRevocation.class)).isEmpty();
      var account = enabled.getBean(TestAccounts.class).register(email, "Synthetic master passphrase!42");
      bearer = account.token();
      owner = enabled.getBean(AuthService.class).requireUser("Bearer " + bearer).getId();
      var jdbc = enabled.getBean(JdbcTemplate.class);
      Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
      browserSession(jdbc, owner, digest('a'), now);
      browserSession(jdbc, owner, digest('b'), now);
      jdbc.update("INSERT INTO verification_recipients (recipient_key, created_at) VALUES (?, ?)",
        "synthetic-recipient", Timestamp.from(now));
      jdbc.update("INSERT INTO verification_challenges (id, recipient_key, delivery_address, purpose, owner_id, "
        + "session_digest, created_at, intent_expires_at, session_transport) "
        + "VALUES (?, 'synthetic-recipient', 'owner@example.invalid', 'EXISTING_OWNER', ?, ?, ?, ?, 'BROWSER_COOKIE')",
        UUID.randomUUID(), owner, digest('a'), Timestamp.from(now), Timestamp.from(now.plus(1, ChronoUnit.HOURS)));
      jdbc.update(
        "INSERT INTO browser_csrf_bootstraps (binding_digest, csrf_value, created_at, expires_at) "
          + "VALUES (?, 'synthetic-masked-value', ?, ?)",
        digest('c'), Timestamp.from(now), Timestamp.from(now.plus(5, ChronoUnit.MINUTES)));
      jdbc.update("INSERT INTO browser_csrf_clients (client_key, touched_at) VALUES (?, ?)", digest('d'),
        Timestamp.from(now));
      jdbc.update("INSERT INTO browser_csrf_admissions (id, client_key, accepted_at) VALUES (?, ?, ?)",
        UUID.randomUUID(), digest('d'), Timestamp.from(now));
      bearers = count(jdbc, "SELECT COUNT(*) FROM auth_sessions WHERE transport_kind = 'BEARER'");
      assertThat(bearers).isPositive();
      assertThat(count(jdbc, "SELECT COUNT(*) FROM verification_challenges")).isEqualTo(1);
    }

    // 1b. A value the startup validator refuses never revokes first: the start fails, and the state is still there.
    assertThatThrownBy(() -> start("keynest.browser-session.enabled=FALSE")).isInstanceOf(RuntimeException.class);
    var direct = new JdbcTemplate(new DriverManagerDataSource(DATABASE, "sa", ""));
    assertThat(count(direct, "SELECT COUNT(*) FROM auth_sessions WHERE transport_kind = 'BROWSER_COOKIE'"))
      .isEqualTo(2);
    assertThat(count(direct, "SELECT COUNT(*) FROM browser_csrf_bootstraps")).isEqualTo(1);

    // 1c. D20: a restart with the flag left at auto and the origin set keeps browser sessions on, so nothing is revoked.
    for (String[] properties : List.of(new String[]{"keynest.browser-session.origin=https://keynest.example"},
      new String[]{"keynest.browser-session.enabled=auto", "keynest.browser-session.origin=https://keynest.example"}))
      try (var auto = start(properties)) {
        assertThat(auto.getBeanNamesForType(BrowserSessionRollbackRevocation.class)).isEmpty();
        var jdbc = auto.getBean(JdbcTemplate.class);
        assertThat(count(jdbc, "SELECT COUNT(*) FROM auth_sessions WHERE transport_kind = 'BROWSER_COOKIE'"))
          .isEqualTo(2);
        assertThat(count(jdbc, "SELECT COUNT(*) FROM browser_csrf_sessions")).isEqualTo(2);
        assertThat(count(jdbc, "SELECT COUNT(*) FROM verification_challenges")).isEqualTo(1);
      }

    // 2. Roll back: start with the flag at auto and no origin, so off. The state is gone as soon as the context exists.
    try (var disabled = start()) {
      var jdbc = disabled.getBean(JdbcTemplate.class);
      assertThat(count(jdbc, "SELECT COUNT(*) FROM auth_sessions WHERE transport_kind = 'BROWSER_COOKIE'")).isZero();
      assertThat(count(jdbc, "SELECT COUNT(*) FROM browser_csrf_sessions")).isZero();
      assertThat(count(jdbc, "SELECT COUNT(*) FROM browser_csrf_bootstraps")).isZero();
      assertThat(count(jdbc, "SELECT COUNT(*) FROM verification_challenges")).isZero();
      assertThat(count(jdbc, "SELECT COUNT(*) FROM auth_sessions WHERE transport_kind = 'BEARER'")).isEqualTo(bearers);
      assertThat(count(jdbc, "SELECT COUNT(*) FROM browser_csrf_admissions")).isEqualTo(1);
      assertThat(count(jdbc, "SELECT COUNT(*) FROM browser_csrf_clients")).isEqualTo(1);
      assertThat(disabled.getBean(AuthService.class).requireUser("Bearer " + bearer).getId()).isEqualTo(owner);
    }

    // 3. A second flag-off start has nothing left to revoke and changes nothing.
    try (var again = start("keynest.browser-session.enabled=false")) {
      var jdbc = again.getBean(JdbcTemplate.class);
      assertThat(count(jdbc, "SELECT COUNT(*) FROM auth_sessions WHERE transport_kind = 'BEARER'")).isEqualTo(bearers);
      assertThat(count(jdbc, "SELECT COUNT(*) FROM browser_csrf_admissions")).isEqualTo(1);
    }
  }

  @Test
  void itExistsOnlyWhileTheFlagIsOff() {
    var condition = BrowserSessionRollbackRevocation.class.getAnnotation(ConditionalOnProperty.class);
    assertThat(condition.name()).containsExactly("keynest.browser-session.enabled");
    assertThat(condition.havingValue()).isEqualTo("false");
    assertThat(condition.matchIfMissing()).isTrue();
  }
}
