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
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/** ADR-0023 evidence on PostgreSQL: one winner under concurrency and durable closure across restarts (#399). */
@Testcontainers(disabledWithoutDocker = true)
class PostgresFirstOwnerBootstrapTest {
  private static final String PASSWORD = "Synthetic first owner passphrase!42";

  @Container
  static final PostgreSQLContainer postgres = new PostgreSQLContainer(DockerImageName.parse("postgres:16-alpine"))
    .withDatabaseName("bootstrap").withUsername("keynest").withPassword("disposable_test");

  @Test
  void concurrentCreatesYieldOneOwnerAndBootstrapStaysClosedAfterRestartAndDeletion() throws Exception {
    var source = new DriverManagerDataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
    Flyway.configure().dataSource(source).cleanDisabled(false).load().clean();
    Flyway.configure().dataSource(source).load().migrate();
    var jdbc = new JdbcTemplate(source);
    PasswordHasher hasher = mock(PasswordHasher.class);
    var barrier = new CyclicBarrier(2);
    when(hasher.hashPassword(any(char[].class))).thenAnswer(call -> {
      barrier.await(10, TimeUnit.SECONDS);
      return "synthetic-hash";
    });
    List<String> announced = new ArrayList<>();
    var service = new FirstOwnerBootstrap(source, new DataSourceTransactionManager(source),
      new PasswordHashingService(hasher, 4), (token, minutes) -> announced.add(token), true, System::nanoTime,
      new SecureRandom());
    service.start();
    assertThat(announced).hasSize(1);
    String token = announced.get(0);
    try (var pool = Executors.newFixedThreadPool(2)) {
      var first = pool.submit(() -> service.create(token, "one@example.invalid", PASSWORD));
      var second = pool.submit(() -> service.create(token, "two@example.invalid", PASSWORD));
      assertThat(List.of(first.get(20, TimeUnit.SECONDS), second.get(20, TimeUnit.SECONDS)))
        .containsExactlyInAnyOrder(FirstOwnerBootstrap.Outcome.CREATED, FirstOwnerBootstrap.Outcome.CLOSED);
    }
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM users", Integer.class)).isEqualTo(1);
    assertThat(
      jdbc.queryForObject("SELECT COUNT(*) FROM installation_bootstrap WHERE owner_id IS NOT NULL", Integer.class))
      .isEqualTo(1);
    var restarted = new FirstOwnerBootstrap(source, new DataSourceTransactionManager(source),
      new PasswordHashingService(hasher, 4), (t, minutes) -> announced.add(t), true, System::nanoTime,
      new SecureRandom());
    restarted.start();
    assertThat(restarted.isOpen()).isFalse();
    jdbc.update("DELETE FROM users");
    var afterDeletion = new FirstOwnerBootstrap(source, new DataSourceTransactionManager(source),
      new PasswordHashingService(hasher, 4), (t, minutes) -> announced.add(t), true, System::nanoTime,
      new SecureRandom());
    afterDeletion.start();
    assertThat(afterDeletion.isOpen()).isFalse();
    assertThat(announced).hasSize(1);
  }
}
