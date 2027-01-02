package dev.keynest.manager.migration;

import dev.keynest.manager.ManagerApiApplication;
import dev.keynest.manager.auth.AuthService;
import dev.keynest.manager.auth.PasswordChangeService;
import dev.keynest.manager.auth.AuthSessionRepository;
import dev.keynest.manager.vault.VaultItemRepository;
import dev.keynest.manager.vault.VaultService;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.security.SecureRandom;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Real dump/restore, confined to a disposable container and a separate restore database. */
@Testcontainers(disabledWithoutDocker = true)
class PostgresRestoreIntegrationTest {

  private static final String SOURCE_DB = "keynest_backup_source";
  private static final String RESTORED_DB = "keynest_backup_restored";
  private static final String DUMP_PATH = "/tmp/keynest-restore-rehearsal.dump";

  @Container
  static final PostgreSQLContainer postgres = new PostgreSQLContainer(DockerImageName.parse("postgres:16-alpine"))
    .withDatabaseName(SOURCE_DB).withUsername("keynest").withPassword(UUID.randomUUID().toString());

  @Test
  void restoresAccountsSessionsAndReadableVaultWithTheRetainedKey() throws Exception {
    byte[] key = new byte[32];
    new SecureRandom().nextBytes(key);
    String keyHex = HexFormat.of().formatHex(key);
    Arrays.fill(key, (byte) 0);
    String email = "restore-" + UUID.randomUUID() + "@example.com";
    String password = UUID.randomUUID() + "Aa1!";
    String newPassword = UUID.randomUUID() + "Bb2!";
    AuthService.AuthResponse session;
    UUID itemId;
    byte[] envelope;
    String expectedSecret;
    String sessionDigest;
    char[][] pendingProof = new char[1][];
    String pendingAddress = "pending-" + UUID.randomUUID() + "@example.invalid";

    try {
      // Closing the source context stops application writers before the backup.
      try (ConfigurableApplicationContext source = startManager(SOURCE_DB, keyHex)) {
        AuthService auth = source.getBean(AuthService.class);
        VaultService vault = source.getBean(VaultService.class);
        session = source.getBean(dev.keynest.manager.testing.TestAccounts.class).register(email, password);
        var user = auth.requireUser("Bearer " + session.token());
        itemId = vault.create(user, new VaultService.CreateVaultItemRequest("Restore rehearsal", "https://example.com",
          "demo-user", null, true, null, 90, 14)).id();
        expectedSecret = vault.reveal(user, itemId).password();
        envelope = source.getBean(VaultItemRepository.class).findByIdAndUserId(itemId, user.getId()).orElseThrow()
          .getEnvelopeBytes().clone();
        session = source.getBean(PasswordChangeService.class).change("Bearer " + session.token(),
          password.toCharArray(), newPassword.toCharArray());
        sessionDigest = source.getBean(AuthSessionRepository.class).findAll().getFirst().getTokenDigest();
        var csrf = source.getBean(dev.keynest.manager.auth.csrf.BrowserCsrfState.class);
        assertThat(csrf.admitBootstrap(dev.keynest.manager.auth.SessionTokenDigest.digest(UUID.randomUUID().toString()),
          UUID.randomUUID().toString().toCharArray(), "disposable-restore-csrf"))
          .isEqualTo(dev.keynest.manager.auth.csrf.BrowserCsrfState.Admission.ACCEPTED);
        var state = source.getBean(dev.keynest.manager.auth.verification.VerificationStore.class);
        assertThat(state.admit(new dev.keynest.manager.auth.verification.VerificationRequest(
          dev.keynest.manager.auth.verification.VerificationRequest.Purpose.NEW_ACCOUNT, pendingAddress, pendingAddress,
          null), "disposable-restore-client"))
          .isEqualTo(dev.keynest.manager.auth.verification.VerificationStore.Admission.ACCEPTED);
        try (var claimed = state.claimNext().orElseThrow()) {
          claimed.useToken(value -> pendingProof[0] = value.clone());
        }
      }

      runPostgres("pg_dump", "--username", postgres.getUsername(), "--dbname", SOURCE_DB, "--format=custom", "--file",
        DUMP_PATH);
      // Commit consumption after backup: restoring the older database must not re-authorize this link.
      try (ConfigurableApplicationContext used = startManager(SOURCE_DB, keyHex)) {
        used.getBean(dev.keynest.manager.auth.AccountVerificationService.class).activate(pendingProof[0].clone(),
          (UUID.randomUUID() + " Aa1!").toCharArray());
      }
      runPostgres("createdb", "--username", postgres.getUsername(), RESTORED_DB);
      runPostgres("pg_restore", "--username", postgres.getUsername(), "--dbname", RESTORED_DB, "--exit-on-error",
        "--no-owner", DUMP_PATH);

      // No schema reset: startup must validate the restored Flyway history and JPA mappings.
      try (ConfigurableApplicationContext restored = startManager(RESTORED_DB, keyHex)) {
        JdbcTemplate jdbc = restored.getBean(JdbcTemplate.class);
        assertThat(jdbc.queryForObject("SELECT current_database()", String.class)).isEqualTo(RESTORED_DB);
        assertThat(restored.getBean(Flyway.class).info().current().getVersion().getVersion()).isEqualTo("37");
        restored.getBean(Flyway.class).validate();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM users", Long.class)).isEqualTo(1L);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM auth_sessions", Long.class)).isEqualTo(1L);
        // #461: a start with browser sessions off revokes restored bootstrap bindings; quota history is kept.
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM browser_csrf_bootstraps", Long.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM browser_csrf_admissions", Long.class)).isEqualTo(1L);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM vault_items", Long.class)).isEqualTo(1L);

        AuthService auth = restored.getBean(AuthService.class);
        var user = auth.requireUser("Bearer " + session.token());
        assertThat(user.getId()).isEqualTo(session.userId());
        assertThat(restored.getBean(AuthSessionRepository.class).findByTokenDigest(sessionDigest).isPresent()).isTrue();
        var item = restored.getBean(VaultItemRepository.class).findByIdAndUserId(itemId, user.getId()).orElseThrow();
        assertThat(Arrays.equals(envelope, item.getEnvelopeBytes()))
          .as("restored envelope bytes match the backup source").isTrue();
        String restoredSecret = restored.getBean(VaultService.class).reveal(user, itemId).password();
        // Boolean assertions avoid exposing generated secrets if a regression fails.
        assertThat(expectedSecret.equals(restoredSecret)).as("restored secret is readable with retained key").isTrue();
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> auth.login(email, password))
          .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        assertThat(auth.login(email, newPassword).userId()).isEqualTo(session.userId());
        // Characterize rollback risk in a non-Web context; no worker/endpoints are enabled.
        assertThat(restored.getBean(dev.keynest.manager.auth.verification.VerificationStore.class).canConsume(
          pendingProof[0].clone(), dev.keynest.manager.auth.verification.VerificationRequest.Purpose.NEW_ACCOUNT, null))
          .as("an older database can revive a consumed pending proof before explicit recovery invalidation").isTrue();
      }

      // Reserved rows are test-only: recovery must invalidate every transport namespace.
      try (
        var db = java.sql.DriverManager.getConnection(postgres.getJdbcUrl().replace(SOURCE_DB, RESTORED_DB),
          postgres.getUsername(), postgres.getPassword());
        var sql = db.createStatement()) {
        assertThat(sql.executeUpdate("UPDATE auth_sessions SET transport_kind = 'BROWSER_COOKIE'")).isPositive();
        try (var bind = db.prepareStatement("""
          INSERT INTO browser_csrf_sessions (session_digest, csrf_value, created_at, expires_at)
          SELECT token_digest, ?, created_at, expires_at FROM auth_sessions
          """)) {
          bind.setString(1, UUID.randomUUID().toString());
          assertThat(bind.executeUpdate()).isPositive();
        }
        // A second-factor sign-in challenge restored with the database ends too.
        try (var challenge = db.prepareStatement("""
          INSERT INTO second_factor_challenges (challenge_digest, owner_id, transport, password_digest, attempts_left,
            expires_at) VALUES (?, ?, 'BEARER', ?, 5, now() + interval '5 minutes')
          """)) {
          challenge.setBytes(1, new byte[32]);
          challenge.setObject(2, session.userId());
          challenge.setBytes(3, new byte[32]);
          assertThat(challenge.executeUpdate()).isOne();
        }
        // A saved AI key its owner may have removed since the backup must not come back (ADR-0041 §7).
        try (var saved = db.prepareStatement("""
          INSERT INTO account_ai_keys (owner_id, provider_id, key_id, sealed_key, row_version,
            second_factor_confirmed_at, saved_at) VALUES (?, 'gemini', ?, ?, 1, now(), now())
          """)) {
          saved.setObject(1, session.userId());
          saved.setObject(2, UUID.randomUUID());
          saved.setBytes(3, new byte[64]);
          assertThat(saved.executeUpdate()).isOne();
        }
        // Nor may a run token its owner may have revoked since (ADR-0043 §5).
        try (var token = db.prepareStatement("""
          INSERT INTO run_tokens (token_id, owner_id, token_digest, sealed_details, row_version, created_at, expires_at,
            uses) VALUES (?, ?, ?, ?, 1, now(), now() + interval '30 days', 0)
          """)) {
          token.setObject(1, UUID.randomUUID());
          token.setObject(2, session.userId());
          token.setBytes(3, new byte[32]);
          token.setBytes(4, new byte[64]);
          assertThat(token.executeUpdate()).isOne();
        }
        // Nor a helper's session, a task its owner may no longer allow or an approved run (ADR-0047 §7).
        UUID helper = UUID.randomUUID();
        for (String insert : List.of(
          "INSERT INTO agent_helpers (owner_id, id, sealed_details, row_version, created_at) VALUES (?, ?, ?, 1, now())",
          "INSERT INTO agent_helper_sessions (owner_id, helper_id, sealed_details, kind, digest, row_version, started_at, "
            + "expires_at) VALUES (?, ?, ?, 'SESSION', '\\x01', 1, now(), now() + interval '1 hour')",
          "INSERT INTO agent_tasks (owner_id, helper_id, sealed_details, id, state, row_version, reported_at, allowed_at) "
            + "VALUES (?, ?, ?, gen_random_uuid(), 'ALLOWED', 1, now(), now())",
          "INSERT INTO agent_runs (owner_id, helper_id, sealed_details, id, connection_id, task_id, state, row_version, "
            + "asked_at, ends_at, approved_at) VALUES (?, ?, ?, gen_random_uuid(), gen_random_uuid(), gen_random_uuid(), "
            + "'APPROVED', 1, now(), now() + interval '1 hour', now())"))
          try (var row = db.prepareStatement(insert)) {
            row.setObject(1, session.userId());
            row.setObject(2, helper);
            row.setBytes(3, new byte[64]);
            assertThat(row.executeUpdate()).isOne();
          }
      }
      String recovery;
      try (var input = getClass().getResourceAsStream("/recovery/invalidate-restored-authority.sql")) {
        assertThat(input).isNotNull();
        recovery = new String(input.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
      }
      // All contexts/writers are closed. Run the exact reviewed operator script against only this disposable database.
      runPostgres("psql", "--username", postgres.getUsername(), "--dbname", RESTORED_DB, "--set", "ON_ERROR_STOP=1",
        "--command", recovery);
      try (ConfigurableApplicationContext recovered = startManager(RESTORED_DB, keyHex)) {
        JdbcTemplate jdbc = recovered.getBean(JdbcTemplate.class);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM verification_challenges", Long.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM verification_delivery_jobs", Long.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM auth_sessions", Long.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM second_factor_challenges", Long.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM account_ai_keys", Long.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM run_tokens", Long.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_helper_sessions", Long.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_tasks", Long.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_ask_permissions", Long.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_runs", Long.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM browser_csrf_bootstraps", Long.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM browser_csrf_sessions", Long.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM browser_csrf_clients", Long.class)).isEqualTo(1L);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM browser_csrf_admissions", Long.class)).isEqualTo(1L);
        assertThat(recovered.getBean(dev.keynest.manager.auth.verification.VerificationStore.class).canConsume(
          pendingProof[0].clone(), dev.keynest.manager.auth.verification.VerificationRequest.Purpose.NEW_ACCOUNT, null))
          .isFalse();
        AuthService auth = recovered.getBean(AuthService.class);
        String restoredBearer = session.token();
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> auth.requireUser(restoredBearer))
          .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        var fresh = auth.login(email, newPassword);
        var owner = auth.requireUser(fresh.token());
        assertThat(owner.getId()).isEqualTo(session.userId());
        assertThat(Arrays.equals(envelope, recovered.getBean(VaultItemRepository.class)
          .findByIdAndUserId(itemId, owner.getId()).orElseThrow().getEnvelopeBytes())).isTrue();
        assertThat(expectedSecret.equals(recovered.getBean(VaultService.class).reveal(owner, itemId).password()))
          .as("explicit recovery invalidation preserves readable Vault data and the retained key").isTrue();
      }
    } finally {
      if (pendingProof[0] != null)
        Arrays.fill(pendingProof[0], '\0');
    }
  }

  private static ConfigurableApplicationContext startManager(String database, String keyHex) {
    return new SpringApplicationBuilder(ManagerApiApplication.class).web(WebApplicationType.NONE).run(
      "--spring.datasource.url=" + postgres.getJdbcUrl().replace(SOURCE_DB, database),
      "--spring.datasource.username=" + postgres.getUsername(),
      "--spring.datasource.password=" + postgres.getPassword(),
      "--spring.datasource.driver-class-name=org.postgresql.Driver", "--spring.jpa.hibernate.ddl-auto=validate",
      "--spring.flyway.baseline-on-migrate=false", "--keynest.vault.key-hex=" + keyHex,
      "--keynest.vault.key-id=restore-rehearsal", "--keynest.vault.allow-demo-key=false",
      "--keynest.tools.demo.enabled=false", "--spring.main.banner-mode=off",
      // This rehearsal is about the environment key: the keyring stays off (ADR-0026 keyring-off mode).
      "--keynest.keyring.enabled=false");
  }

  private static void runPostgres(String... command) throws Exception {
    var result = postgres.execInContainer(command);
    // Dump contents and command output remain inside the disposable test environment.
    assertThat(result.getExitCode()).as("PostgreSQL rehearsal command succeeded: " + command[0]).isZero();
  }
}
