package dev.keynest.manager.keyring;

import dev.keynest.manager.instance.InstallationClaim;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * ADR-0026 §3, mutual exclusion: the scheduled master key rotation, the Seal and keyring migration, the data key reseal
 * and the rollback anchor's compaction (ADR-0025 §2) never run at the same time. The batch jobs try the lock and skip a
 * tick while another job runs; the rotation and the compaction wait for a running job to finish.
 *
 * <p>
 * ADR-0027 §8: the lock is also refused while this instance does not hold the installation claim, so no keyring job
 * starts on an instance that lost it. Shutdown waits only for the lock ({@link #awaitIdle(Duration)}).
 */
@Component
public final class KeyringJobLock {
  private static final Logger LOG = LoggerFactory.getLogger(KeyringJobLock.class);

  private final ReentrantLock lock = new ReentrantLock();
  private final ObjectProvider<InstallationClaim> claim;

  /** For tests and contexts without a claim: only the lock itself. */
  public KeyringJobLock() {
    this.claim = null;
  }

  @Autowired
  public KeyringJobLock(ObjectProvider<InstallationClaim> claim) {
    this.claim = claim;
  }

  /** Takes the lock if no other keyring job holds it. A batch job skips its tick when this returns {@code false}. */
  public boolean tryLock() {
    return lock.tryLock() && claimed();
  }

  /** Waits at most {@code wait} for the lock; {@code false} when another job kept it, or the wait was interrupted. */
  public boolean tryLock(Duration wait) {
    try {
      return lock.tryLock(wait.toMillis(), TimeUnit.MILLISECONDS) && claimed();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return false;
    }
  }

  /**
   * Waits at most {@code wait} for a running keyring job to finish, whether or not this instance holds the claim. For
   * shutdown, which must not clear the keyring under a running job.
   */
  public boolean awaitIdle(Duration wait) {
    try {
      if (!lock.tryLock(wait.toMillis(), TimeUnit.MILLISECONDS))
        return false;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return false;
    }
    lock.unlock();
    return true;
  }

  /** Releases a lock just taken when this instance no longer holds the installation claim. */
  private boolean claimed() {
    InstallationClaim held = claim == null ? null : claim.getIfAvailable();
    if (held == null || held.holdsForJob())
      return true;
    lock.unlock();
    LOG.warn("Keyring job refused: this instance does not hold the installation claim (ADR-0027 §8).");
    return false;
  }

  public void unlock() {
    lock.unlock();
  }
}
