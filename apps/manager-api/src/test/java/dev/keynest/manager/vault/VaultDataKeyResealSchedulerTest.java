package dev.keynest.manager.vault;

import dev.keynest.manager.testing.DirectJobLeases;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import dev.keynest.manager.keyring.KeyringJobLock;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class VaultDataKeyResealSchedulerTest {

  @Test
  void theIntervalIsBounded() {
    var reseal = mock(VaultDataKeyReseal.class);
    var jobs = new KeyringJobLock();
    for (long bad : new long[]{999, 3_600_001})
      assertThatThrownBy(() -> new VaultDataKeyResealScheduler(reseal, jobs, DirectJobLeases.alwaysHeld(), bad))
        .hasMessage("keynest.keyring.reseal.interval-millis must be 1000 to 3600000");
    assertThatCode(() -> new VaultDataKeyResealScheduler(reseal, jobs, DirectJobLeases.alwaysHeld(), 1000))
      .doesNotThrowAnyException();
    assertThatCode(() -> new VaultDataKeyResealScheduler(reseal, jobs, DirectJobLeases.alwaysHeld(), 3_600_000))
      .doesNotThrowAnyException();
  }

  @Test
  void aFailedBatchIsContainedForTheNextTick() {
    var reseal = mock(VaultDataKeyReseal.class);
    when(reseal.runBatch()).thenThrow(new IllegalStateException("synthetic database outage"));
    var jobs = new KeyringJobLock();
    assertThatCode(() -> new VaultDataKeyResealScheduler(reseal, jobs, DirectJobLeases.alwaysHeld(), 30_000).tick())
      .doesNotThrowAnyException();
    verify(reseal).runBatch();
    assertThat(jobs.tryLock()).as("the job lock is released").isTrue();
    jobs.unlock();
  }

  @Test
  void skipsATickWhileAScheduledRotationHoldsTheKeyringJobLock() throws Exception {
    var reseal = mock(VaultDataKeyReseal.class);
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
    var scheduler = new VaultDataKeyResealScheduler(reseal, jobs, DirectJobLeases.alwaysHeld(), 30_000);
    scheduler.tick();
    verify(reseal, never()).runBatch();
    release.countDown();
    rotation.join(10_000);
    scheduler.tick();
    verify(reseal).runBatch();
  }
}
