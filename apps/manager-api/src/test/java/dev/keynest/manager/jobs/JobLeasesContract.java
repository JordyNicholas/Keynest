package dev.keynest.manager.jobs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** ADR-0027 §6: two instances sharing one database run a leased job one at a time, on H2 and on PostgreSQL. */
abstract class JobLeasesContract {
  private JdbcTemplate jdbc;
  private JobLeases first;
  private JobLeases second;
  private final UUID secondHolder = UUID.randomUUID();

  /** A migrated database; leases left by an earlier test are removed before each test. */
  abstract DriverManagerDataSource migratedDatabase();

  static DriverManagerDataSource migrate(DriverManagerDataSource source) {
    Flyway.configure().dataSource(source).locations("classpath:db/migration").load().migrate();
    return source;
  }

  @BeforeEach
  void database() {
    jdbc = new JdbcTemplate(migratedDatabase());
    jdbc.update("DELETE FROM job_leases");
    first = new JobLeases(jdbc, UUID.randomUUID(), Duration.ofSeconds(3));
    second = new JobLeases(jdbc, secondHolder, Duration.ofSeconds(3));
  }

  @AfterEach
  void stop() {
    first.stop();
    second.stop();
  }

  @Test
  void aRunHoldsTheLeaseAndReleasesItAtTheEnd() {
    AtomicBoolean secondRan = new AtomicBoolean();
    boolean ran = first.runExclusive("cleanup", Duration.ofSeconds(1),
      () -> secondRan.set(second.runExclusive("cleanup", Duration.ofSeconds(1), () -> {
      })));

    assertThat(ran).isTrue();
    assertThat(secondRan).isFalse();
    assertThat(second.runExclusive("cleanup", Duration.ofSeconds(1), () -> {
    })).isTrue();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM job_leases", Long.class)).isOne();
  }

  @Test
  void jobsHaveSeparateLeases() {
    AtomicBoolean otherRan = new AtomicBoolean();
    first.runExclusive("cleanup", Duration.ofSeconds(1),
      () -> otherRan.set(second.runExclusive("migration", Duration.ofSeconds(1), () -> {
      })));

    assertThat(otherRan).isTrue();
  }

  @Test
  void aLeaseLeftByAStoppedInstanceEndsOnItsOwn() {
    assertThat(first.claim("cleanup", 1)).isTrue();
    assertThat(second.claim("cleanup", 1)).isFalse();

    jdbc.update("UPDATE job_leases SET lease_until = CURRENT_TIMESTAMP - (5 * INTERVAL '1' SECOND)");

    assertThat(second.claim("cleanup", 1)).isTrue();
    assertThat(first.claim("cleanup", 1)).isFalse();
  }

  @Test
  void theHolderMayClaimItsOwnLeaseAgain() {
    assertThat(first.claim("cleanup", 60)).isTrue();
    assertThat(first.claim("cleanup", 60)).isTrue();
    assertThat(second.claim("cleanup", 60)).isFalse();
  }

  @Test
  void aLongRunRenewsItsLease() throws Exception {
    // Minimum lease 3 seconds, renewed every second: a 4.5-second run would lose an unrenewed lease.
    CountDownLatch started = new CountDownLatch(1);
    CountDownLatch finish = new CountDownLatch(1);
    Thread run = new Thread(() -> first.runExclusive("migration", Duration.ofMillis(100), () -> {
      started.countDown();
      await(finish);
    }));
    run.start();
    assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
    Thread.sleep(4500);
    assertThat(second.claim("migration", 3)).isFalse();
    finish.countDown();
    run.join(5000);
    assertThat(second.claim("migration", 3)).isTrue();
  }

  @Test
  void aFailedRunStillReleasesItsLease() {
    assertThatThrownBy(() -> first.runExclusive("cleanup", Duration.ofSeconds(1), () -> {
      throw new IllegalStateException("batch failed");
    })).isInstanceOf(IllegalStateException.class);

    assertThat(second.runExclusive("cleanup", Duration.ofSeconds(1), () -> {
    })).isTrue();
  }

  @Test
  void anUnreachableDatabaseSkipsTheRun() {
    JobLeases broken = new JobLeases(
      new JdbcTemplate(new DriverManagerDataSource("jdbc:h2:mem:none;IFEXISTS=TRUE", "sa", "")), UUID.randomUUID(),
      Duration.ofSeconds(3));
    AtomicInteger runs = new AtomicInteger();
    try {
      assertThat(broken.runExclusive("cleanup", Duration.ofSeconds(1), runs::incrementAndGet)).isFalse();
    } finally {
      broken.stop();
    }
    assertThat(runs).hasValue(0);
  }

  @Test
  void leasesAreTwiceTheIntervalAndNeverShorterThanTheMinimum() {
    JobLeases production = new JobLeases(jdbc);
    try {
      assertThat(production.leaseSeconds(Duration.ofSeconds(5))).isEqualTo(300);
      assertThat(production.leaseSeconds(Duration.ofMinutes(5))).isEqualTo(600);
      assertThat(production.leaseSeconds(Duration.ofMillis(150_500))).isEqualTo(301);
    } finally {
      production.stop();
    }
    assertThatThrownBy(() -> first.leaseSeconds(Duration.ZERO)).isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void onlyOneOfTwoInstancesClaimingAtOnceWins() throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      for (int round = 0; round < 40; round++) {
        String job = "race-" + round;
        if (round % 2 == 1)
          // An expired lease left by a third instance: both try to take it over.
          jdbc.update("INSERT INTO job_leases (job_name, holder, lease_until) "
            + "VALUES (?, ?, CURRENT_TIMESTAMP - (5 * INTERVAL '1' SECOND))", job, UUID.randomUUID());
        CyclicBarrier together = new CyclicBarrier(2);
        Future<Boolean> a = pool.submit(() -> claimAt(together, first, job));
        Future<Boolean> b = pool.submit(() -> claimAt(together, second, job));
        boolean firstWon = a.get(30, TimeUnit.SECONDS);
        boolean secondWon = b.get(30, TimeUnit.SECONDS);
        assertThat(firstWon ^ secondWon).as("exactly one winner in round %d", round).isTrue();
      }
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  void aRunThatLostItsLeaseNeitherRenewsNorReleasesTheNewHoldersLease() throws Exception {
    // ADR-0027 required evidence: a job that loses its lease mid-run does not take the lease back.
    CountDownLatch started = new CountDownLatch(1);
    CountDownLatch finish = new CountDownLatch(1);
    Thread run = new Thread(() -> first.runExclusive("migration", Duration.ofMillis(100), () -> {
      started.countDown();
      await(finish);
    }));
    run.start();
    assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
    jdbc.update("UPDATE job_leases SET lease_until = CURRENT_TIMESTAMP - (5 * INTERVAL '1' SECOND)");
    assertThat(second.claim("migration", 60)).isTrue();

    Thread.sleep(2500); // at least two renewal attempts by the first run
    finish.countDown();
    run.join(5000);

    assertThat(jdbc.queryForObject("SELECT holder FROM job_leases WHERE job_name = 'migration'", UUID.class))
      .isEqualTo(secondHolder);
    assertThat(jdbc.queryForObject(
      "SELECT COUNT(*) FROM job_leases WHERE job_name = 'migration' AND lease_until > CURRENT_TIMESTAMP", Long.class))
      .isOne();
    assertThat(first.claim("migration", 60)).isFalse();
  }

  @Test
  void leasesRefuseToJoinACallersTransaction() {
    TransactionSynchronizationManager.setActualTransactionActive(true);
    try {
      assertThatThrownBy(() -> first.runExclusive("cleanup", Duration.ofSeconds(1), () -> {
      })).isInstanceOf(IllegalStateException.class);
    } finally {
      TransactionSynchronizationManager.setActualTransactionActive(false);
    }
  }

  private static boolean claimAt(CyclicBarrier together, JobLeases leases, String job) throws Exception {
    together.await(10, TimeUnit.SECONDS);
    try {
      return leases.claim(job, 60);
    } catch (DataAccessException refused) {
      // runExclusive counts a refused claim as "not this time".
      return false;
    }
  }

  @Test
  void intervalsAreReadAsScheduledReadsThem() {
    assertThat(JobLeases.interval("PT30S")).isEqualTo(Duration.ofSeconds(30));
    assertThat(JobLeases.interval("5000")).isEqualTo(Duration.ofSeconds(5));
    assertThatThrownBy(() -> JobLeases.interval(" ")).isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void jobNamesAreChecked() {
    assertThatThrownBy(() -> first.runExclusive("Clean up; DROP", Duration.ofSeconds(1), () -> {
    })).isInstanceOf(IllegalArgumentException.class);
  }

  private static void await(CountDownLatch latch) {
    try {
      latch.await(30, TimeUnit.SECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
  }
}
