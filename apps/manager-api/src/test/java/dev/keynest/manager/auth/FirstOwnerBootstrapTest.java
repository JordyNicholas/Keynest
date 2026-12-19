package dev.keynest.manager.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.keynest.manager.security.PasswordHashingService;
import dev.keynest.seal.PasswordHasher;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** ADR-0023 first-owner bootstrap against a migrated H2 database (#399). */
class FirstOwnerBootstrapTest {
  private static final String PASSWORD = "Synthetic first owner passphrase!42";
  private final AtomicLong now = new AtomicLong();
  private final List<String> announced = new ArrayList<>();
  private DriverManagerDataSource source;
  private JdbcTemplate jdbc;
  private PasswordHashingService passwords;

  @BeforeEach
  void freshDatabase() {
    String url = "jdbc:h2:mem:bootstrap-" + UUID.randomUUID()
      + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";
    source = new DriverManagerDataSource(url, "sa", "");
    Flyway.configure().dataSource(source).load().migrate();
    jdbc = new JdbcTemplate(source);
    PasswordHasher hasher = mock(PasswordHasher.class);
    when(hasher.hashPassword(any(char[].class))).thenReturn("synthetic-hash");
    passwords = new PasswordHashingService(hasher, 4);
  }

  private FirstOwnerBootstrap bootstrap(boolean enabled) {
    return bootstrap(enabled, passwords);
  }

  private FirstOwnerBootstrap bootstrap(boolean enabled, PasswordHashingService hashing) {
    var service = new FirstOwnerBootstrap(source, new DataSourceTransactionManager(source), hashing,
      (token, minutes) -> announced.add(token), enabled, now::get, new SecureRandom());
    service.start();
    return service;
  }

  @Test
  void emptyInstallationAnnouncesOneTokenAndCreatesAnUnverifiedOwnerOnce() {
    var service = bootstrap(true);
    service.start();
    assertThat(announced).hasSize(1);
    assertThat(announced.get(0)).hasSize(43);
    assertThat(service.isOpen()).isTrue();
    String token = announced.get(0);
    assertThat(service.create(token, " First.Owner@Example.invalid ", PASSWORD))
      .isEqualTo(FirstOwnerBootstrap.Outcome.CREATED);
    var owner = jdbc.queryForMap("SELECT * FROM users");
    assertThat(owner.get("email")).isEqualTo("first.owner@example.invalid");
    assertThat(owner.get("password_hash")).isEqualTo("synthetic-hash");
    assertThat(owner.get("legacy_access_granted")).isEqualTo(Boolean.TRUE);
    assertThat(owner.get("email_verified_at")).isNull();
    assertThat(owner.get("delivery_email")).isNull();
    assertThat(jdbc.queryForObject("SELECT owner_id FROM installation_bootstrap WHERE id = 1", UUID.class))
      .isEqualTo(owner.get("id"));
    assertThat(service.isOpen()).isFalse();
    assertThat(service.create(token, "second@example.invalid", PASSWORD)).isEqualTo(FirstOwnerBootstrap.Outcome.CLOSED);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM users", Integer.class)).isEqualTo(1);
  }

  @Test
  void setupIsAnonymousPasswordWorkFromTheResolvedClient() {
    PasswordHashingService spied = org.mockito.Mockito.spy(passwords);
    var service = bootstrap(true, spied);
    assertThat(service.create(announced.get(0), "owner@example.invalid", PASSWORD, "203.0.113.7"))
      .isEqualTo(FirstOwnerBootstrap.Outcome.CREATED);
    var work = org.mockito.ArgumentCaptor.forClass(PasswordHashingService.Work.class);
    org.mockito.Mockito.verify(spied).hashAndClear(work.capture(), any(char[].class));
    assertThat(work.getValue().kind()).isEqualTo(PasswordHashingService.Kind.ANONYMOUS);
    assertThat(work.getValue().clientBucket()).isEqualTo("203.0.113.7");
  }

  @Test
  void wrongTokensAreRejectedWithoutInvalidatingTheRealOne() {
    var service = bootstrap(true);
    for (String wrong : new String[]{null, "", "short", "A".repeat(43), announced.get(0) + "x"})
      assertThat(service.create(wrong, "owner@example.invalid", PASSWORD))
        .isEqualTo(FirstOwnerBootstrap.Outcome.INVALID_TOKEN);
    assertThat(service.isOpen()).isTrue();
    assertThat(service.create(announced.get(0), "owner@example.invalid", PASSWORD))
      .isEqualTo(FirstOwnerBootstrap.Outcome.CREATED);
  }

  @Test
  void invalidEmailOrPasswordIsRejectedAndKeepsTheTokenUsable() {
    var service = bootstrap(true);
    String token = announced.get(0);
    for (String email : new String[]{null, "not-an-address", "Name <owner@example.invalid>", "owner@-bad.invalid"})
      assertThat(service.create(token, email, PASSWORD)).isEqualTo(FirstOwnerBootstrap.Outcome.INVALID_REQUEST);
    for (String password : new String[]{null, "", " ".repeat(20), "short"})
      assertThat(service.create(token, "owner@example.invalid", password))
        .isEqualTo(FirstOwnerBootstrap.Outcome.INVALID_REQUEST);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM users", Integer.class)).isZero();
    assertThat(service.create(token, "owner@example.invalid", PASSWORD)).isEqualTo(FirstOwnerBootstrap.Outcome.CREATED);
  }

  @Test
  void theWindowEndsAfterSixtyMinutes() {
    var service = bootstrap(true);
    now.addAndGet(TimeUnit.MINUTES.toNanos(59));
    assertThat(service.isOpen()).isTrue();
    now.addAndGet(TimeUnit.MINUTES.toNanos(1));
    assertThat(service.isOpen()).isFalse();
    assertThat(service.create(announced.get(0), "owner@example.invalid", PASSWORD))
      .isEqualTo(FirstOwnerBootstrap.Outcome.CLOSED);
  }

  @Test
  void disabledOrPopulatedInstallationsNeverAnnounceAToken() {
    assertThat(bootstrap(false).isOpen()).isFalse();
    jdbc.update("INSERT INTO users (id, email, password_hash, created_at, legacy_access_granted) "
      + "VALUES (?, 'existing@example.invalid', 'h', CURRENT_TIMESTAMP, TRUE)", UUID.randomUUID());
    assertThat(bootstrap(true).isOpen()).isFalse();
    assertThat(announced).isEmpty();
  }

  @Test
  void deletingTheBootstrappedOwnerKeepsBootstrapClosedAfterRestart() {
    var service = bootstrap(true);
    assertThat(service.create(announced.get(0), "owner@example.invalid", PASSWORD))
      .isEqualTo(FirstOwnerBootstrap.Outcome.CREATED);
    jdbc.update("DELETE FROM users");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM installation_bootstrap WHERE owner_id IS NULL", Integer.class))
      .isEqualTo(1);
    var restarted = bootstrap(true);
    assertThat(restarted.isOpen()).isFalse();
    assertThat(announced).hasSize(1);
  }

  @Test
  void ownersCreatedThroughAnotherPathCloseBootstrapForCreation() {
    var service = bootstrap(true);
    jdbc.update("INSERT INTO users (id, email, password_hash, created_at, legacy_access_granted) "
      + "VALUES (?, 'other@example.invalid', 'h', CURRENT_TIMESTAMP, TRUE)", UUID.randomUUID());
    assertThat(service.create(announced.get(0), "owner@example.invalid", PASSWORD))
      .isEqualTo(FirstOwnerBootstrap.Outcome.CLOSED);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM installation_bootstrap", Integer.class)).isZero();
  }

  @Test
  void concurrentCreatesYieldExactlyOneOwner() throws Exception {
    PasswordHasher hasher = mock(PasswordHasher.class);
    var barrier = new CyclicBarrier(2);
    when(hasher.hashPassword(any(char[].class))).thenAnswer(call -> {
      barrier.await(5, TimeUnit.SECONDS);
      return "synthetic-hash";
    });
    var service = bootstrap(true, new PasswordHashingService(hasher, 4));
    String token = announced.get(0);
    try (var pool = Executors.newFixedThreadPool(2)) {
      var first = pool.submit(() -> service.create(token, "one@example.invalid", PASSWORD));
      var second = pool.submit(() -> service.create(token, "two@example.invalid", PASSWORD));
      var outcomes = List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS));
      assertThat(outcomes).containsExactlyInAnyOrder(FirstOwnerBootstrap.Outcome.CREATED,
        FirstOwnerBootstrap.Outcome.CLOSED);
    }
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM users", Integer.class)).isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM installation_bootstrap", Integer.class)).isEqualTo(1);
  }

  @Test
  void migrationClosesInstallationsThatAlreadyHaveOwners() {
    String url = "jdbc:h2:mem:bootstrap-upgrade-" + UUID.randomUUID()
      + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";
    var upgrade = new DriverManagerDataSource(url, "sa", "");
    Flyway.configure().dataSource(upgrade).target("12").load().migrate();
    var db = new JdbcTemplate(upgrade);
    db.update("INSERT INTO users (id, email, password_hash, created_at, legacy_access_granted) "
      + "VALUES (?, 'existing@example.invalid', 'h', CURRENT_TIMESTAMP, TRUE)", UUID.randomUUID());
    assertThat(Flyway.configure().dataSource(upgrade).load().migrate().migrationsExecuted).isEqualTo(14);
    assertThat(db.queryForObject("SELECT COUNT(*) FROM installation_bootstrap WHERE owner_id IS NULL", Integer.class))
      .isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM installation_bootstrap", Integer.class)).isZero();
  }
}
