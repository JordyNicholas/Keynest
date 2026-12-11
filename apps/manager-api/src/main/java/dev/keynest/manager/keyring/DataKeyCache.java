package dev.keynest.manager.keyring;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Unwrapped data keys in memory only (ADR-0026 §1), keyed by user ID and data key ID. Bounded by entry count, least
 * recently used first, and by idle time. Evicted and cleared keys are overwritten, on a best-effort basis. Nothing here
 * logs.
 */
final class DataKeyCache {

  private record Key(UUID userId, String dataKeyId) {
  }

  private static final class Entry {
    private final byte[] key;
    private Instant lastUsed;

    private Entry(byte[] key, Instant lastUsed) {
      this.key = key;
      this.lastUsed = lastUsed;
    }
  }

  private final int maxEntries;
  private final Duration idleTimeout;
  private final Clock clock;
  private final LinkedHashMap<Key, Entry> entries = new LinkedHashMap<>(16, 0.75f, true);

  DataKeyCache(int maxEntries, Duration idleTimeout, Clock clock) {
    if (maxEntries < 1)
      throw new IllegalArgumentException("keynest.keyring.cache.max-entries must be at least 1");
    if (idleTimeout == null || idleTimeout.isNegative() || idleTimeout.isZero())
      throw new IllegalArgumentException("keynest.keyring.cache.idle-timeout must be positive");
    this.maxEntries = maxEntries;
    this.idleTimeout = idleTimeout;
    this.clock = Objects.requireNonNull(clock, "clock");
  }

  /** A fresh copy of the cached key, which the caller owns; empty when it is not cached or has been idle too long. */
  synchronized Optional<byte[]> get(UUID userId, String dataKeyId) {
    Instant now = clock.instant();
    evictIdle(now);
    Entry entry = entries.get(new Key(userId, dataKeyId));
    if (entry == null)
      return Optional.empty();
    entry.lastUsed = now;
    return Optional.of(entry.key.clone());
  }

  /** Caches a copy of {@code key}; the caller keeps and clears its own array. */
  synchronized void put(UUID userId, String dataKeyId, byte[] key) {
    Instant now = clock.instant();
    evictIdle(now);
    Entry previous = entries.put(new Key(userId, dataKeyId), new Entry(key.clone(), now));
    if (previous != null)
      Arrays.fill(previous.key, (byte) 0);
    Iterator<Entry> oldest = entries.values().iterator();
    while (entries.size() > maxEntries && oldest.hasNext()) {
      Arrays.fill(oldest.next().key, (byte) 0);
      oldest.remove();
    }
  }

  /** Drops and clears one entry, if cached. */
  synchronized void remove(UUID userId, String dataKeyId) {
    Entry entry = entries.remove(new Key(userId, dataKeyId));
    if (entry != null)
      Arrays.fill(entry.key, (byte) 0);
  }

  /** Drops and clears every entry idle for at least the idle timeout. */
  synchronized void evictIdle() {
    evictIdle(clock.instant());
  }

  synchronized int size() {
    return entries.size();
  }

  /** Clears every entry, for shutdown and for a rotation that changes a key. */
  synchronized void clear() {
    entries.values().forEach(entry -> Arrays.fill(entry.key, (byte) 0));
    entries.clear();
  }

  private void evictIdle(Instant now) {
    Iterator<Map.Entry<Key, Entry>> iterator = entries.entrySet().iterator();
    while (iterator.hasNext()) {
      Entry entry = iterator.next().getValue();
      if (!entry.lastUsed.plus(idleTimeout).isAfter(now)) {
        Arrays.fill(entry.key, (byte) 0);
        iterator.remove();
      }
    }
  }
}
