package dev.keynest.manager.instance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.keynest.manager.config.KeyringProperties;
import dev.keynest.manager.keyring.KeyringJobLock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** ADR-0027 §8: the installation claim and its fence, on H2 and on PostgreSQL. */
abstract class InstallationClaimContract {
  static final ClaimHolding.Timing QUICK = new ClaimHolding.Timing(Duration.ofSeconds(3), Duration.ofMillis(500),
    Duration.ofSeconds(2), Duration.ofMillis(800), Duration.ofMillis(100));

  private JdbcTemplate jdbc;
  private TransactionTemplate transaction;
  private final List<ClaimHolding> taken = new ArrayList<>();
  private final AtomicInteger losses = new AtomicInteger();

  /** A migrated database. */
  abstract DriverManagerDataSource migratedDatabase();

  /** Whether a takeover waits for writes that checked the old generation (PostgreSQL's FOR SHARE). */
  abstract boolean takeoverWaitsForWriters();

  static DriverManagerDataSource migrate(DriverManagerDataSource source) {
    Flyway.configure().dataSource(source).locations("classpath:db/migration").load().migrate();
    return source;
  }

  @BeforeEach
  void database() {
    DriverManagerDataSource source = migratedDatabase();
    jdbc = new JdbcTemplate(source);
    transaction = new TransactionTemplate(new DataSourceTransactionManager(source));
    jdbc.update("UPDATE installation_claim SET holder = NULL, claim_until = TIMESTAMP WITH TIME ZONE "
      + "'1970-01-01 00:00:00+00'");
  }

  @AfterEach
  void release() {
    taken.forEach(ClaimHolding::release);
  }

  private ClaimHolding take(ClaimHolding.Timing timing, java.util.function.LongSupplier nanos) {
    ClaimHolding holding = ClaimHolding.take(jdbc, UUID.randomUUID(), timing, nanos, losses::incrementAndGet);
    taken.add(holding);
    return holding;
  }

  private ClaimHolding take() {
    return take(QUICK, System::nanoTime);
  }

  private long fence() {
    return jdbc.queryForObject("SELECT generation FROM installation_fence", Long.class);
  }

  private void expire() {
    jdbc.update("UPDATE installation_claim SET claim_until = CURRENT_TIMESTAMP - (5 * INTERVAL '1' SECOND)");
  }

  @Test
  void aSecondInstanceIsRefusedWhileTheClaimIsHeld() {
    long before = fence();
    ClaimHolding first = take();

    assertThat(first.generation()).isEqualTo(before + 1);
    assertThatThrownBy(this::take).isInstanceOf(IllegalStateException.class)
      .hasMessageContaining("another API instance with the keyring on holds the installation claim");
    assertThat(fence()).isEqualTo(before + 1);
    assertThat(first.holdsForJob()).isTrue();
  }

  @Test
  void renewalsKeepTheClaimPastItsFirstLifetime() throws Exception {
    ClaimHolding first = take();
    Thread.sleep(4000);

    assertThatThrownBy(this::take).isInstanceOf(IllegalStateException.class);
    assertThat(first.holdsForJob()).isTrue();
    assertThat(losses).hasValue(0);
  }

  @Test
  void aCleanStopLetsTheNextInstanceTakeTheClaimAtOnce() {
    ClaimHolding first = take();
    first.release();

    ClaimHolding next = take();
    assertThat(next.generation()).isEqualTo(first.generation() + 1);
  }

  @Test
  void aStartWaitsForAClaimThatIsAboutToEnd() {
    take();
    ClaimHolding.Timing patient = new ClaimHolding.Timing(Duration.ofSeconds(3), Duration.ofSeconds(30),
      Duration.ofSeconds(40), Duration.ofSeconds(5), Duration.ofMillis(100));
    // The first holder's next renewal is 500 ms away; stop it renewing, as a crashed instance would.
    taken.get(0).release();
    jdbc.update(
      "UPDATE installation_claim SET claim_until = CURRENT_TIMESTAMP + (CAST(? AS BIGINT) * INTERVAL '1' " + "SECOND)",
      1);

    assertThat(take(patient, System::nanoTime).generation()).isEqualTo(taken.get(0).generation() + 1);
  }

  @Test
  void anInstanceWhoseClaimWasTakenOverStopsWritingAndExits() {
    ClaimHolding old = take();
    expire();
    ClaimHolding next = take();

    old.renew();

    assertThat(losses).hasValue(1);
    assertThat(old.lost()).isTrue();
    assertThat(old.holdsForJob()).isFalse();
    assertThatThrownBy(() -> transaction.executeWithoutResult(status -> old.verifyInTransaction(jdbc)))
      .isInstanceOf(InstallationClaimLost.class);
    transaction.executeWithoutResult(status -> next.verifyInTransaction(jdbc));
    assertThat(next.holdsForJob()).isTrue();
  }

  @Test
  void aWriteWithAnOldGenerationIsRefusedEvenBeforeARenewalNotices() {
    ClaimHolding old = take();
    expire();
    take();

    assertThatThrownBy(() -> transaction.executeWithoutResult(status -> old.verifyInTransaction(jdbc)))
      .isInstanceOf(InstallationClaimLost.class);
    assertThat(losses).hasValue(1);
  }

  @Test
  void aLateRenewalStopsWritesAndJobs() {
    AtomicLong now = new AtomicLong(0);
    ClaimHolding.Timing manual = new ClaimHolding.Timing(Duration.ofSeconds(60), Duration.ofHours(1),
      Duration.ofSeconds(30), Duration.ofMillis(800), Duration.ofMillis(100));
    ClaimHolding held = take(manual, now::get);
    assertThat(held.holdsForJob()).isTrue();

    now.addAndGet(Duration.ofSeconds(31).toNanos());

    assertThat(held.holdsForJob()).isFalse();
    assertThatThrownBy(() -> transaction.executeWithoutResult(status -> held.verifyInTransaction(jdbc)))
      .isInstanceOf(InstallationClaimLost.class);
    assertThat(losses).hasValue(1);
  }

  @Test
  void aFailedRenewalStopsWritesAndJobs() {
    ClaimHolding held = take();
    held.use(new JdbcTemplate(new DriverManagerDataSource("jdbc:h2:mem:none;IFEXISTS=TRUE", "sa", "")));

    held.renew();

    assertThat(losses).hasValue(1);
    assertThat(held.lost()).isTrue();
  }

  @Test
  void aTakeoverWaitsForAWriteThatCheckedTheOldGeneration() throws Exception {
    org.junit.jupiter.api.Assumptions.assumeTrue(takeoverWaitsForWriters());
    ClaimHolding old = take();
    java.util.concurrent.CountDownLatch checked = new java.util.concurrent.CountDownLatch(1);
    java.util.concurrent.CountDownLatch commit = new java.util.concurrent.CountDownLatch(1);
    CompletableFuture<Void> write = CompletableFuture.runAsync(() -> transaction.executeWithoutResult(status -> {
      old.verifyInTransaction(jdbc);
      checked.countDown();
      try {
        commit.await(20, TimeUnit.SECONDS);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
      }
    }));
    assertThat(checked.await(10, TimeUnit.SECONDS)).isTrue();
    expire();
    ClaimHolding.Timing patient = new ClaimHolding.Timing(Duration.ofSeconds(3), Duration.ofMillis(500),
      Duration.ofSeconds(2), Duration.ofSeconds(20), Duration.ofMillis(100));
    CompletableFuture<ClaimHolding> next = CompletableFuture.supplyAsync(() -> take(patient, System::nanoTime));

    Thread.sleep(1500);
    assertThat(next).isNotDone();
    commit.countDown();
    write.get(10, TimeUnit.SECONDS);
    assertThat(next.get(20, TimeUnit.SECONDS).generation()).isEqualTo(old.generation() + 1);
  }

  @Test
  void writesEnlistTheFenceOnceAndReadsDoNot() {
    ClaimHolding held = take();
    InstallationClaim claim = new InstallationClaim(jdbc, held);

    transaction.executeWithoutResult(status -> {
      claim.enlistWrite();
      claim.enlistWrite();
      assertThat(TransactionSynchronizationManager.getSynchronizations()).hasSize(1);
    });
    TransactionTemplate readOnly = new TransactionTemplate(transaction.getTransactionManager());
    readOnly.setReadOnly(true);
    readOnly.executeWithoutResult(status -> {
      claim.enlistWrite();
      assertThat(TransactionSynchronizationManager.getSynchronizations()).isEmpty();
    });
    claim.enlistWrite(); // outside a transaction: nothing to enlist
  }

  @Test
  void aWriteCommitsOnlyWhileTheFenceHolds() {
    ClaimHolding old = take();
    InstallationClaim claim = new InstallationClaim(jdbc, old);
    transaction.executeWithoutResult(status -> claim.enlistWrite());

    expire();
    take();

    assertThatThrownBy(() -> transaction.executeWithoutResult(status -> {
      claim.enlistWrite();
      jdbc.update("UPDATE installation_claim SET holder = holder");
    })).isInstanceOf(InstallationClaimLost.class);
  }

  @Test
  void keyringJobsDoNotStartOnAnInstanceThatLostTheClaim() throws Exception {
    ClaimHolding old = take();
    InstallationClaim claim = new InstallationClaim(jdbc, old);
    @SuppressWarnings("unchecked")
    ObjectProvider<InstallationClaim> provider = mock(ObjectProvider.class);
    when(provider.getIfAvailable()).thenReturn(claim);
    KeyringJobLock jobs = new KeyringJobLock(provider);

    assertThat(jobs.tryLock()).isTrue();
    jobs.unlock();
    expire();
    take();

    assertThat(jobs.tryLock()).isFalse();
    assertThat(jobs.tryLock(Duration.ofMillis(10))).isFalse();
    // The lock itself was given back: another thread finds it free, as shutdown does.
    assertThat(CompletableFuture.supplyAsync(() -> jobs.awaitIdle(Duration.ZERO)).get(5, TimeUnit.SECONDS)).isTrue();
  }

  @Test
  void withTheKeyringOffNothingIsClaimed() {
    KeyringProperties off = new KeyringProperties();
    off.setEnabled(false);
    long before = fence();

    @SuppressWarnings("unchecked")
    ObjectProvider<ClaimLossAction> noAction = mock(ObjectProvider.class);
    InstallationClaim claim = new InstallationClaim(off, jdbc, noAction);

    assertThat(claim.active()).isFalse();
    assertThat(claim.holdsForJob()).isTrue();
    transaction.executeWithoutResult(status -> {
      claim.enlistWrite();
      assertThat(TransactionSynchronizationManager.getSynchronizations()).isEmpty();
    });
    assertThat(fence()).isEqualTo(before);
  }

  @Test
  void aKeyringJobStopsCommittingBetweenBatchesOnceTheClaimIsTaken() {
    ClaimHolding old = take();
    InstallationClaim claim = new InstallationClaim(jdbc, old);
    TransactionTemplate fenced = InstallationClaim.fenced(claim, transaction.getTransactionManager());
    UUID marker = UUID.randomUUID();

    fenced.executeWithoutResult(status -> jdbc.update("UPDATE installation_claim SET holder = holder"));
    expire();
    ClaimHolding next = take();

    assertThatThrownBy(
      () -> fenced.executeWithoutResult(status -> jdbc.update("UPDATE installation_fence SET holder = ?", marker)))
      .isInstanceOf(InstallationClaimLost.class);
    assertThat(jdbc.queryForObject("SELECT holder FROM installation_fence", UUID.class)).isNotEqualTo(marker);
    assertThat(losses).hasValue(1);
    assertThat(next.holdsForJob()).isTrue();
  }

  @Test
  void aGenerationThatARestoreBroughtBackIsNotTakenForThisInstances() {
    ClaimHolding old = take();
    InstallationClaim claim = new InstallationClaim(jdbc, old);
    // A restore from a backup taken before the old instance's claim puts the fence back one generation.
    jdbc.update("UPDATE installation_fence SET generation = generation - 1, holder = NULL");
    expire();
    ClaimHolding next = take();
    assertThat(next.generation()).isEqualTo(old.generation());

    assertThat(old.holdsForJob()).isFalse();
    assertThatThrownBy(() -> transaction.executeWithoutResult(status -> claim.enlistWrite()))
      .isInstanceOf(InstallationClaimLost.class);
    assertThat(next.holdsForJob()).isTrue();
  }

  @Test
  void aRenewalThatRunsIntoACleanStopIsNoLoss() {
    ClaimHolding held = take();
    held.release();

    held.renew();

    assertThat(losses).hasValue(0);
    assertThat(held.lost()).isFalse();
    assertThatThrownBy(() -> held.verifyInTransaction(jdbc)).isInstanceOf(InstallationClaimLost.class)
      .hasMessageContaining("released the claim");
    assertThat(take().generation()).isEqualTo(held.generation() + 1);
  }

  @Test
  void aStartRefusesAtOnceWhenTheDatabaseFails() {
    jdbc.execute("ALTER TABLE installation_claim RENAME TO installation_claim_moved");
    try {
      long started = System.nanoTime();
      ClaimHolding.Timing slow = new ClaimHolding.Timing(Duration.ofSeconds(3), Duration.ofMillis(500),
        Duration.ofSeconds(2), Duration.ofSeconds(30), Duration.ofMillis(100));
      assertThatThrownBy(() -> take(slow, System::nanoTime)).isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("the database refused it");
      assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(10));
    } finally {
      jdbc.execute("ALTER TABLE installation_claim_moved RENAME TO installation_claim");
    }
  }
}
