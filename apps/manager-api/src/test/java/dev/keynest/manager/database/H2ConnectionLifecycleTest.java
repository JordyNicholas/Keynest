package dev.keynest.manager.database;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariDataSource;
import dev.keynest.manager.ManagerApiApplication;
import dev.keynest.manager.auth.AuthService;
import dev.keynest.manager.auth.SessionTokenDigest;
import dev.keynest.manager.auth.verification.VerificationRequest;
import dev.keynest.manager.auth.verification.VerificationRequest.OwnerBinding;
import dev.keynest.manager.auth.verification.VerificationRequest.Purpose;
import dev.keynest.manager.auth.verification.VerificationStore;
import dev.keynest.manager.testing.TestAccounts;
import dev.keynest.manager.vault.VaultItemRepository;
import dev.keynest.manager.vault.VaultService;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.Files;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

/** No connection is pinned open to make CHECK constraints pass; no mail/provider or public service. */
class H2ConnectionLifecycleTest {
  @Test
  void verificationWritesRemainValidAfterUnpooledMigrationConnectionCloses() throws Exception {
    String url = "jdbc:h2:mem:lifecycle-" + UUID.randomUUID()
      + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";
    try {
      Flyway.configure().dataSource(url, "sa", "").load().migrate();
      exerciseVerification(new DriverManagerDataSource(url, "sa", ""));
    } finally {
      try (var db = DriverManager.getConnection(url, "sa", ""); var sql = db.createStatement()) {
        sql.execute("SHUTDOWN");
      }
    }
  }

  @Test
  void fileBackedRestartRetainsKeyReadableVaultAndVerificationWrites(@TempDir Path directory) throws Exception {
    String url = "jdbc:h2:file:" + directory.resolve("lifecycle").toAbsolutePath()
      + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE";
    String key = key(), password = UUID.randomUUID() + "Aa1!";
    AuthService.AuthResponse session;
    UUID item;
    String expected;
    byte[] envelope;
    Path state = Files.createDirectory(directory.resolve("state"),
      PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
    try (var first = start(url, key, state)) {
      session = first.getBean(TestAccounts.class).register("file-" + UUID.randomUUID() + "@example.invalid", password);
      var owner = first.getBean(AuthService.class).requireUser(session.token());
      var vault = first.getBean(VaultService.class);
      item = vault.create(owner, new VaultService.CreateVaultItemRequest("Connection lifecycle",
        "https://example.invalid", "synthetic-user", null, true, null, 90, 14)).id();
      expected = vault.reveal(owner, item).password();
      envelope = first.getBean(VaultItemRepository.class).findByIdAndUserId(item, owner.getId()).orElseThrow()
        .getEnvelopeBytes().clone();
    }
    try (var restarted = start(url, key, state)) {
      var source = restarted.getBean(HikariDataSource.class);
      restarted.getBean(Flyway.class).validate();
      var owner = restarted.getBean(AuthService.class).requireUser(session.token());
      assertThat(expected.equals(restarted.getBean(VaultService.class).reveal(owner, item).password())).isTrue();
      assertThat(Arrays.equals(envelope, restarted.getBean(VaultItemRepository.class)
        .findByIdAndUserId(item, owner.getId()).orElseThrow().getEnvelopeBytes())).isTrue();
      exerciseVerification(source);
    } finally {
      Arrays.fill(envelope, (byte) 0);
    }
  }

  static void retire(HikariDataSource source) throws Exception {
    int before;
    try (var leased = source.getConnection()) {
      before = sessionId(leased);
      // Close every idle physical connection and mark the leased one for closure when returned.
      source.getHikariPoolMXBean().softEvictConnections();
    }
    try (var replacement = source.getConnection()) {
      assertThat(sessionId(replacement) != before).isTrue();
    }
  }

  private static int sessionId(Connection db) throws Exception {
    try (var sql = db.createStatement(); var row = sql.executeQuery("SELECT SESSION_ID()")) {
      if (!row.next())
        throw new IllegalStateException("Missing disposable connection identity");
      return row.getInt(1);
    }
  }

  static void exerciseVerification(DataSource source) throws Exception {
    var jdbc = new JdbcTemplate(source);
    var manager = new DataSourceTransactionManager(source);
    var store = new VerificationStore(source, manager, Clock.systemUTC());
    UUID owner = UUID.randomUUID();
    String email = "owner-" + owner + "@example.invalid";
    String digest = SessionTokenDigest.digest(UUID.randomUUID().toString());
    var now = OffsetDateTime.now(ZoneOffset.UTC);
    jdbc.update("INSERT INTO users (id,email,password_hash,created_at,legacy_access_granted) VALUES (?,?,?,?,TRUE)",
      owner, email, "synthetic-unused-hash", now);
    jdbc.update("INSERT INTO auth_sessions (id,user_id,token_digest,created_at,expires_at) VALUES (?,?,?,?,?)",
      UUID.randomUUID(), owner, digest, now, now.plusHours(1));
    for (Purpose purpose : Purpose.values()) {
      String recipient = purpose == Purpose.EXISTING_OWNER ? email : "signup-" + UUID.randomUUID() + "@example.invalid";
      var binding = purpose == Purpose.EXISTING_OWNER ? new OwnerBinding(owner, digest) : null;
      assertThat(store.admit(new VerificationRequest(purpose, recipient, recipient, binding), "lifecycle-client"))
        .isEqualTo(VerificationStore.Admission.ACCEPTED);
      try (var delivery = store.claimNext().orElseThrow()) {
        assertThat(store.canDeliver(delivery)).isTrue();
        assertThat(store.finish(delivery, VerificationStore.DeliveryResult.SENT)).isTrue();
        // Reject invalid purpose/status/outcome for the right reason, not a closed-session evaluation error.
        for (String invalid : new String[]{"UPDATE verification_challenges SET purpose = 'UNKNOWN'",
          "UPDATE verification_delivery_jobs SET status = 'UNKNOWN'",
          "UPDATE verification_delivery_jobs SET outcome = 'UNKNOWN'"}) {
          assertThat(violatesCheck(source, invalid)).isTrue();
        }
        AtomicReference<char[]> proof = new AtomicReference<>();
        delivery.useToken(value -> proof.set(value.clone()));
        try {
          assertThat(store.canConsume(proof.get().clone(), purpose, binding)).isTrue();
          boolean consumed = new TransactionTemplate(manager)
            .execute(status -> store.consume(proof.get().clone(), purpose, binding).isPresent());
          assertThat(consumed).isTrue();
        } finally {
          Arrays.fill(proof.get(), '\0');
        }
      }
    }
  }

  private static boolean violatesCheck(DataSource source, String query) throws Exception {
    try (var db = source.getConnection(); var sql = db.createStatement()) {
      try {
        sql.executeUpdate(query);
        return false;
      } catch (SQLException failure) {
        return "23513".equals(failure.getSQLState());
      }
    }
  }

  static String key() {
    byte[] bytes = new byte[32];
    new SecureRandom().nextBytes(bytes);
    try {
      return HexFormat.of().formatHex(bytes);
    } finally {
      Arrays.fill(bytes, (byte) 0);
    }
  }

  /** The keyring is on by default (ADR-0026): its state directory persists next to the file database. */
  private static ConfigurableApplicationContext start(String url, String key, Path state) {
    return new SpringApplicationBuilder(ManagerApiApplication.class).web(WebApplicationType.NONE).run(
      "--spring.datasource.url=" + url, "--spring.datasource.username=sa", "--spring.datasource.password=",
      "--spring.datasource.driver-class-name=org.h2.Driver", "--spring.flyway.baseline-on-migrate=false",
      "--keynest.vault.key-hex=" + key, "--keynest.vault.key-id=lifecycle-rehearsal",
      "--keynest.vault.allow-demo-key=false", "--keynest.tools.demo.enabled=false", "--spring.main.banner-mode=off",
      "--keynest.state-dir=" + state);
  }
}
