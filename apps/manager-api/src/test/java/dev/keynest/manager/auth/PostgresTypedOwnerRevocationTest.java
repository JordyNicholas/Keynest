package dev.keynest.manager.auth;

import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

@SpringBootTest
@Testcontainers(disabledWithoutDocker = true)
class PostgresTypedOwnerRevocationTest extends TypedOwnerRevocationContract {
  @org.junit.jupiter.api.Test
  void typedRevocationActuallyWaitsForTheSharedPostgresOwnerLock() throws Exception {
    var locked = new java.util.concurrent.CountDownLatch(1);
    var release = new java.util.concurrent.CountDownLatch(1);
    try (var workers = java.util.concurrent.Executors.newFixedThreadPool(2)) {
      var holder = workers.submit(
        () -> new org.springframework.transaction.support.TransactionTemplate(manager).executeWithoutResult(tx -> {
          users.findForPolicyUpdate(bearer.userId()).orElseThrow();
          locked.countDown();
          try {
            if (!release.await(15, java.util.concurrent.TimeUnit.SECONDS))
              throw new IllegalStateException("Coordination timed out");
          } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Coordination interrupted");
          }
        }));
      try {
        org.assertj.core.api.Assertions.assertThat(locked.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        var mutation = workers.submit(() -> revocation.revokeAuthenticated(browser, password.toCharArray()));
        boolean waiting = false;
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(8);
        while (!waiting && System.nanoTime() < deadline) {
          waiting = jdbc.queryForObject(
            "SELECT COUNT(*) FROM pg_stat_activity WHERE datname = current_database() AND wait_event_type = 'Lock' AND pid <> pg_backend_pid()",
            Long.class) > 0;
          if (!waiting)
            Thread.sleep(25);
        }
        org.assertj.core.api.Assertions.assertThat(waiting && !mutation.isDone()).isTrue();
        release.countDown();
        mutation.get(15, java.util.concurrent.TimeUnit.SECONDS);
      } finally {
        release.countDown();
      }
      holder.get(15, java.util.concurrent.TimeUnit.SECONDS);
    } finally {
      release.countDown();
    }
  }
  @Container
  static final PostgreSQLContainer postgres = new PostgreSQLContainer(DockerImageName.parse("postgres:16-alpine"))
    .withDatabaseName("typed_revocation").withUsername("keynest").withPassword("disposable-test");
  @DynamicPropertySource
  static void database(DynamicPropertyRegistry registry) {
    registry.add("spring.datasource.url", postgres::getJdbcUrl);
    registry.add("spring.datasource.username", postgres::getUsername);
    registry.add("spring.datasource.password", postgres::getPassword);
    registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
  }
}
