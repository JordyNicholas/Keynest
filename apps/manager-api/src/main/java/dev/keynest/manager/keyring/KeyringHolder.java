package dev.keynest.manager.keyring;

import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Function;

/**
 * The keyring the running API uses, and the lock that lets a scheduled rotation replace it while the API serves
 * requests (ADR-0026 §3).
 *
 * <ul>
 * <li>Code that reads master key bytes does so under the read lock, through {@link #read}, so a replaced keyring is
 * never cleared while it is in use.</li>
 * <li>Creating a new data key wraps it under the active master key and holds the read lock until its transaction
 * completes ({@link #holdUntilTransactionCompletes}). A rotation therefore waits for every data key wrapped under the
 * old key to be committed, and the re-wrap that follows it sees them.</li>
 * <li>{@link #install} writes the next keyring file and swaps it in under the write lock. It waits a bounded time for
 * the lock: while it waits, new readers wait too, so a write that holds the read lock and waits for one of them gives up
 * the deadlock when the attempt times out.</li>
 * </ul>
 *
 * The holder never clears a keyring it replaced: the caller that made the next one owns the previous one. {@link #close}
 * clears the current one.
 */
final class KeyringHolder implements AutoCloseable {

  /** How long {@link #install} waits for the write lock in one attempt. */
  static final Duration INSTALL_WAIT = Duration.ofSeconds(10);

  /** How many times {@link #install} tries before it gives up. */
  static final int INSTALL_ATTEMPTS = 6;

  /** Writes a keyring file; for the running API, the atomic write into the state directory. */
  @FunctionalInterface
  interface FileWriter {
    void write(KeyringFile keyring);
  }

  private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
  private final Duration installWait;
  private final int installAttempts;
  private volatile KeyringFile current;

  KeyringHolder(KeyringFile keyring) {
    this(keyring, INSTALL_WAIT, INSTALL_ATTEMPTS);
  }

  KeyringHolder(KeyringFile keyring, Duration installWait, int installAttempts) {
    this.current = Objects.requireNonNull(keyring, "keyring");
    this.installWait = Objects.requireNonNull(installWait, "installWait");
    if (installAttempts < 1)
      throw new IllegalArgumentException("installAttempts must be positive");
    this.installAttempts = installAttempts;
  }

  /**
   * The keyring in use now. Its key bytes may be cleared once it is replaced, so key bytes are read only through
   * {@link #read}; IDs, states and dates are safe to read from this snapshot.
   */
  KeyringFile current() {
    return current;
  }

  /** Runs {@code reader} on the current keyring under the read lock. {@code reader} copies any key bytes it keeps. */
  <T> T read(Function<KeyringFile, T> reader) {
    lock.readLock().lock();
    try {
      return reader.apply(current);
    } finally {
      lock.readLock().unlock();
    }
  }

  /**
   * Takes the read lock until the current transaction completes, committed or rolled back, and returns the keyring to
   * use meanwhile. Needs an active transaction with synchronization.
   */
  KeyringFile holdUntilTransactionCompletes() {
    if (!TransactionSynchronizationManager.isSynchronizationActive())
      throw new IllegalStateException("data key writes need the vault write transaction");
    lock.readLock().lock();
    try {
      TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
        @Override
        public void afterCompletion(int status) {
          lock.readLock().unlock();
        }
      });
    } catch (RuntimeException e) {
      lock.readLock().unlock();
      throw e;
    }
    return current;
  }

  /**
   * Writes {@code next} with {@code writer} and makes it the current keyring, under the write lock. When the lock stays
   * busy for every attempt, or the write fails, nothing changes and this throws; {@code next} stays the caller's.
   */
  void install(KeyringFile next, FileWriter writer) {
    Objects.requireNonNull(next, "next");
    Objects.requireNonNull(writer, "writer");
    boolean locked = false;
    try {
      for (int attempt = 0; attempt < installAttempts && !locked; attempt++)
        locked = lock.writeLock().tryLock(installWait.toMillis(), TimeUnit.MILLISECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("keyring busy: interrupted while waiting for vault writes to finish", e);
    }
    if (!locked)
      throw new IllegalStateException("keyring busy: vault writes kept the keyring in use");
    try {
      writer.write(next);
      current = next;
    } finally {
      lock.writeLock().unlock();
    }
  }

  /**
   * Clears the keyring on shutdown. Waits for vault writes holding it for one install wait; a lock that stays held (for
   * example by a transaction that never completed) does not keep the key bytes in memory or block shutdown.
   */
  @Override
  public void close() {
    boolean locked = false;
    try {
      locked = lock.writeLock().tryLock(installWait.toMillis(), TimeUnit.MILLISECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    try {
      current.destroy();
    } finally {
      if (locked)
        lock.writeLock().unlock();
    }
  }
}
