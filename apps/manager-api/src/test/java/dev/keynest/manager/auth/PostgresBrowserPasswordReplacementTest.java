package dev.keynest.manager.auth;

import dev.keynest.manager.testing.TestStateDirectories;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
@Testcontainers(disabledWithoutDocker = true)
@DirtiesContext
@SpringBootTest(properties = "spring.datasource.hikari.transaction-isolation=TRANSACTION_REPEATABLE_READ")
class PostgresBrowserPasswordReplacementTest extends BrowserPasswordReplacementContract {
  @org.junit.jupiter.api.Test
  void twoReplacementsWaitOnTheOwnerAndOnlyOneCanCommitWithARepeatableReadPool() throws Exception {
    var locked = new java.util.concurrent.CountDownLatch(1);
    var release = new java.util.concurrent.CountDownLatch(1);
    var independent = new PasswordChangeService(auth, passwords, legacy, proof, core);
    try (var workers = java.util.concurrent.Executors.newFixedThreadPool(3)) {
      var holder = workers.submit(
        () -> new org.springframework.transaction.support.TransactionTemplate(manager).executeWithoutResult(tx -> {
          users.findForPolicyUpdate(browser.ownerId()).orElseThrow();
          locked.countDown();
          try {
            await(release);
          } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Coordination interrupted");
          }
        }));
      try {
        await(locked);
        var first = workers.submit(() -> replace(changes));
        var second = workers.submit(() -> replace(independent));
        boolean waiting = false;
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(8);
        while (!waiting && System.nanoTime() < deadline) {
          waiting = jdbc.queryForObject(
            "SELECT COUNT(*) FROM pg_stat_activity WHERE datname = current_database() AND wait_event_type = 'Lock' AND pid <> pg_backend_pid()",
            Long.class) >= 2;
          if (!waiting)
            Thread.sleep(25);
        }
        org.assertj.core.api.Assertions.assertThat(waiting && !first.isDone() && !second.isDone()).isTrue();
        release.countDown();
        int one = first.get(15, java.util.concurrent.TimeUnit.SECONDS),
          two = second.get(15, java.util.concurrent.TimeUnit.SECONDS);
        org.assertj.core.api.Assertions.assertThat((one == 200 && two == 401) || (one == 401 && two == 200)).isTrue();
      } finally {
        release.countDown();
      }
      holder.get(15, java.util.concurrent.TimeUnit.SECONDS);
    } finally {
      release.countDown();
    }
    org.assertj.core.api.Assertions.assertThat(count("auth_sessions")).isEqualTo(1);
  }
  @Container
  static final PostgreSQLContainer postgres = new PostgreSQLContainer(DockerImageName.parse("postgres:16-alpine"))
    .withDatabaseName("browser_password").withUsername("keynest").withPassword("disposable-test");
  @DynamicPropertySource
  static void database(DynamicPropertyRegistry registry) {
    registry.add("spring.datasource.url", postgres::getJdbcUrl);
    TestStateDirectories.register(registry);
    registry.add("spring.datasource.username", postgres::getUsername);
    registry.add("spring.datasource.password", postgres::getPassword);
    registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
  }
}
