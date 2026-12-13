package dev.keynest.manager.keyring;

import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * ADR-0026 §3, mutual exclusion: the scheduled master key rotation, the Seal and keyring migration, the data key reseal
 * and the rollback anchor's compaction (ADR-0025 §2) never run at the same time. The batch jobs try the lock and skip a
 * tick while another job runs; the rotation and the compaction wait for a running job to finish.
 */
@Component
public final class KeyringJobLock {

  private final ReentrantLock lock = new ReentrantLock();

  /** Takes the lock if no other keyring job holds it. A batch job skips its tick when this returns {@code false}. */
  public boolean tryLock() {
    return lock.tryLock();
  }

  /** Waits at most {@code wait} for the lock; {@code false} when another job kept it, or the wait was interrupted. */
  public boolean tryLock(Duration wait) {
    try {
      return lock.tryLock(wait.toMillis(), TimeUnit.MILLISECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return false;
    }
  }

  public void unlock() {
    lock.unlock();
  }
}
