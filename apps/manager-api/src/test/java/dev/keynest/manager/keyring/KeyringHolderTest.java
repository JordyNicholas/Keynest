package dev.keynest.manager.keyring;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The running API's keyring and its lock (ADR-0026 §3, scheduled rotation). */
class KeyringHolderTest {

  private final SweepFixture db = new SweepFixture();

  @Test
  void anInstallWaitsForATransactionThatWrappedUnderTheOldKey() throws Exception {
    KeyringFile first = SweepFixture.keyring(0, null);
    KeyringFile second = SweepFixture.keyring(1, null);
    KeyringHolder holder = new KeyringHolder(first, Duration.ofMillis(200), 1);
    CountDownLatch held = new CountDownLatch(1);
    CountDownLatch commit = new CountDownLatch(1);
    AtomicReference<KeyringFile> seen = new AtomicReference<>();
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      Future<?> write = pool.submit(() -> db.transactions.executeWithoutResult(status -> {
        seen.set(holder.holdUntilTransactionCompletes());
        held.countDown();
        await(commit);
      }));
      assertThat(held.await(10, TimeUnit.SECONDS)).isTrue();
      assertThat(seen.get()).isSameAs(first);

      // While the write's transaction is open, an install gives up and changes nothing.
      assertThatThrownBy(() -> holder.install(second, keyring -> {
        throw new AssertionError("must not write while a transaction holds the keyring");
      })).hasMessage("keyring busy: vault writes kept the keyring in use");
      assertThat(holder.current()).isSameAs(first);

      // Once it commits, the install goes through.
      commit.countDown();
      write.get(10, TimeUnit.SECONDS);
      AtomicReference<KeyringFile> written = new AtomicReference<>();
      holder.install(second, written::set);
      assertThat(written.get()).isSameAs(second);
      assertThat(holder.current()).isSameAs(second);
    } finally {
      commit.countDown();
      pool.shutdownNow();
    }
  }

  @Test
  void aWriteThatHoldsTheKeyringCanStillReadItWhileAnInstallIsWaiting() throws Exception {
    KeyringFile first = SweepFixture.keyring(0, null);
    KeyringHolder holder = new KeyringHolder(first, Duration.ofSeconds(5), 1);
    CountDownLatch held = new CountDownLatch(1);
    CountDownLatch installing = new CountDownLatch(1);
    CountDownLatch read = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      Future<String> write = pool.submit(() -> db.transactions.execute(status -> {
        holder.holdUntilTransactionCompletes();
        held.countDown();
        await(installing);
        // The install is now queued for the write lock; a nested read in the same transaction must not wait for it.
        String id = holder.read(keyring -> keyring.active().id());
        read.countDown();
        return id;
      }));
      assertThat(held.await(10, TimeUnit.SECONDS)).isTrue();
      Future<?> install = pool.submit(() -> holder.install(SweepFixture.keyring(1, null), keyring -> {
      }));
      Thread.sleep(200);
      installing.countDown();
      assertThat(read.await(3, TimeUnit.SECONDS)).as("no self-deadlock").isTrue();
      assertThat(write.get(10, TimeUnit.SECONDS)).isEqualTo(first.active().id());
      install.get(10, TimeUnit.SECONDS);
    } finally {
      installing.countDown();
      pool.shutdownNow();
    }
  }

  @Test
  void aRolledBackTransactionReleasesTheKeyringToo() {
    KeyringHolder holder = new KeyringHolder(SweepFixture.keyring(0, null), Duration.ofMillis(200), 1);
    assertThatThrownBy(() -> db.transactions.executeWithoutResult(status -> {
      holder.holdUntilTransactionCompletes();
      throw new IllegalStateException("synthetic rollback");
    })).hasMessage("synthetic rollback");
    KeyringFile next = SweepFixture.keyring(1, null);
    holder.install(next, keyring -> {
    });
    assertThat(holder.current()).isSameAs(next);
  }

  @Test
  void holdingTheKeyringNeedsATransaction() {
    KeyringHolder holder = new KeyringHolder(SweepFixture.keyring(0, null));
    assertThatThrownBy(holder::holdUntilTransactionCompletes)
      .hasMessage("data key writes need the vault write transaction");
    // Nothing was left locked.
    KeyringFile next = SweepFixture.keyring(1, null);
    holder.install(next, keyring -> {
    });
    assertThat(holder.current()).isSameAs(next);
  }

  @Test
  void aFailedWriteKeepsTheCurrentKeyring() {
    KeyringFile first = SweepFixture.keyring(0, null);
    KeyringHolder holder = new KeyringHolder(first);
    assertThatThrownBy(() -> holder.install(SweepFixture.keyring(1, null), keyring -> {
      throw new IllegalStateException("synthetic disk full");
    })).hasMessage("synthetic disk full");
    assertThat(holder.current()).isSameAs(first);
    byte[] key = holder.<byte[]>read(keyring -> keyring.active().keyCopy());
    assertThat(key).isEqualTo(first.active().keyCopy());
  }

  @Test
  void closeClearsTheCurrentKeyring() {
    KeyringFile keyring = SweepFixture.keyring(0, null);
    new KeyringHolder(keyring).close();
    assertThat(keyring.active().keyCopy()).containsOnly(0);
  }

  @Test
  void anInterruptedInstallChangesNothing() {
    KeyringFile first = SweepFixture.keyring(0, null);
    KeyringHolder holder = new KeyringHolder(first);
    Thread.currentThread().interrupt();
    try {
      assertThatThrownBy(() -> holder.install(SweepFixture.keyring(1, null), keyring -> {
      })).hasMessageStartingWith("keyring busy: interrupted");
      assertThat(Thread.interrupted()).isTrue();
    } finally {
      Thread.interrupted();
    }
    assertThat(holder.current()).isSameAs(first);
  }

  private static void await(CountDownLatch latch) {
    try {
      latch.await(10, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

}
