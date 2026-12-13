package dev.keynest.manager.keyring;

import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * ADR-0026 §3, mutual exclusion: the scheduled master key rotation, the Seal and keyring migration and the data key
 * reseal never run at the same time. The batch jobs try the lock and skip a tick while a rotation runs; the rotation
 * waits for a running batch to finish.
 */
@Component
public final class KeyringJobLock {

  private final ReentrantLock lock = new ReentrantLock();

  /** Takes the lock if no other keyring job holds it. A batch job skips its tick when this returns {@code false}. */
  public boolean tryLock() {
    return lock.tryLock();
  }

  /** Waits at most {@code wait} for the lock; {@code false} when another job kept it, or the wait was interrupted. */
  boolean tryLock(Duration wait) {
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
