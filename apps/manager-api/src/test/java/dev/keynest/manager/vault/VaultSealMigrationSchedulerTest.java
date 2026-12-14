package dev.keynest.manager.vault;

import dev.keynest.manager.jobs.JobLeases;
import dev.keynest.manager.testing.DirectJobLeases;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import dev.keynest.manager.keyring.KeyringJobLock;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class VaultSealMigrationSchedulerTest {
  private final ApplicationContextRunner runner = new ApplicationContextRunner()
    .withBean(VaultSealMigration.class, () -> mock(VaultSealMigration.class)).withBean(KeyringJobLock.class)
    .withUserConfiguration(VaultSealMigrationScheduler.class).withBean(JobLeases.class, DirectJobLeases::alwaysHeld)
    .withPropertyValues("keynest.vault.seal-migration.interval-millis=3600000");

  @Test
  void runsOnlyWhenTheOperatorEnabledTheSealOrTheKeyringMigration() {
    runner.run(context -> assertThat(context).doesNotHaveBean(VaultSealMigrationScheduler.class));
    runner.withPropertyValues("keynest.vault.seal-migration.enabled=false", "keynest.keyring.migration.enabled=false")
      .run(context -> assertThat(context).doesNotHaveBean(VaultSealMigrationScheduler.class));
    runner.withPropertyValues("keynest.vault.seal-migration.enabled=true")
      .run(context -> assertThat(context).hasSingleBean(VaultSealMigrationScheduler.class));
    runner.withPropertyValues("keynest.keyring.migration.enabled=true")
      .run(context -> assertThat(context).hasSingleBean(VaultSealMigrationScheduler.class));
  }

  @Test
  void aFailedBatchIsContainedForTheNextTick() {
    var migration = mock(VaultSealMigration.class);
    when(migration.runBatch()).thenThrow(new IllegalStateException("synthetic database outage"));
    assertThatCode(
      () -> new VaultSealMigrationScheduler(migration, new KeyringJobLock(), DirectJobLeases.alwaysHeld(), 5000).tick())
      .doesNotThrowAnyException();
    verify(migration).runBatch();
  }

  @Test
  void skipsATickWhileAScheduledRotationHoldsTheKeyringJobLock() throws Exception {
    var migration = mock(VaultSealMigration.class);
    var jobs = new KeyringJobLock();
    var held = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    Thread rotation = new Thread(() -> {
      jobs.tryLock();
      held.countDown();
      try {
        release.await(10, TimeUnit.SECONDS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      } finally {
        jobs.unlock();
      }
    });
    rotation.start();
    assertThat(held.await(10, TimeUnit.SECONDS)).isTrue();
    var scheduler = new VaultSealMigrationScheduler(migration, jobs, DirectJobLeases.alwaysHeld(), 5000);
    scheduler.tick();
    verify(migration, never()).runBatch();
    release.countDown();
    rotation.join(10_000);
    scheduler.tick();
    verify(migration).runBatch();
    assertThat(jobs.tryLock()).isTrue();
    jobs.unlock();
  }
}
