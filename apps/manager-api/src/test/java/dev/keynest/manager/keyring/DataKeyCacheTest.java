package dev.keynest.manager.keyring;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The unwrapped data key cache (ADR-0026 §1): bounded, idle-evicted, keyed by user, and copies in and out. */
class DataKeyCacheTest {

  private static final UUID ALICE = UUID.fromString("00000000-0000-4000-8000-00000000000a");
  private static final UUID BOB = UUID.fromString("00000000-0000-4000-8000-00000000000b");
  private static final String DK = "dk:" + "ab".repeat(16);

  private final MutableClock clock = new MutableClock();

  @Test
  void aKeyIsFoundOnlyUnderTheUserItWasCachedFor() {
    DataKeyCache cache = new DataKeyCache(8, Duration.ofMinutes(10), clock);
    cache.put(ALICE, DK, key(1));

    assertThat(cache.get(ALICE, DK)).hasValueSatisfying(found -> assertThat(found).isEqualTo(key(1)));
    assertThat(cache.get(BOB, DK)).isEmpty();
    assertThat(cache.get(ALICE, "dk:" + "cd".repeat(16))).isEmpty();
  }

  @Test
  void aScheduledSweepDropsIdleKeysWithoutAnyRequestAndRemoveDropsOneKey() {
    DataKeyCache cache = new DataKeyCache(8, Duration.ofMinutes(10), clock);
    cache.put(ALICE, DK, key(1));
    cache.put(BOB, DK, key(2));
    cache.remove(BOB, DK);
    assertThat(cache.size()).isEqualTo(1);

    clock.advance(Duration.ofMinutes(9));
    cache.evictIdle();
    assertThat(cache.size()).isEqualTo(1);
    clock.advance(Duration.ofMinutes(1));
    cache.evictIdle();
    assertThat(cache.size()).isZero();
  }

  @Test
  void keysAreCopiedInAndOut() {
    DataKeyCache cache = new DataKeyCache(8, Duration.ofMinutes(10), clock);
    byte[] mine = key(2);
    cache.put(ALICE, DK, mine);
    Arrays.fill(mine, (byte) 0);

    byte[] first = cache.get(ALICE, DK).orElseThrow();
    assertThat(first).isEqualTo(key(2));
    Arrays.fill(first, (byte) 0);
    assertThat(cache.get(ALICE, DK).orElseThrow()).isEqualTo(key(2));
  }

  @Test
  void theLeastRecentlyUsedEntryLeavesFirstBeyondTheBound() {
    DataKeyCache cache = new DataKeyCache(2, Duration.ofMinutes(10), clock);
    cache.put(ALICE, "dk:" + "01".repeat(16), key(1));
    cache.put(ALICE, "dk:" + "02".repeat(16), key(2));
    cache.get(ALICE, "dk:" + "01".repeat(16));
    cache.put(ALICE, "dk:" + "03".repeat(16), key(3));

    assertThat(cache.size()).isEqualTo(2);
    assertThat(cache.get(ALICE, "dk:" + "02".repeat(16))).isEmpty();
    assertThat(cache.get(ALICE, "dk:" + "01".repeat(16))).isPresent();
    assertThat(cache.get(ALICE, "dk:" + "03".repeat(16))).isPresent();
  }

  @Test
  void anIdleEntryLeavesAfterTheTimeoutAndUseKeepsItAlive() {
    DataKeyCache cache = new DataKeyCache(8, Duration.ofMinutes(10), clock);
    cache.put(ALICE, DK, key(4));
    cache.put(BOB, DK, key(5));
    clock.advance(Duration.ofMinutes(9));
    assertThat(cache.get(ALICE, DK)).isPresent();
    clock.advance(Duration.ofMinutes(2));

    assertThat(cache.get(BOB, DK)).isEmpty();
    assertThat(cache.get(ALICE, DK)).isPresent();
    clock.advance(Duration.ofMinutes(10));
    assertThat(cache.get(ALICE, DK)).isEmpty();
    assertThat(cache.size()).isZero();
  }

  @Test
  void clearEmptiesTheCache() {
    DataKeyCache cache = new DataKeyCache(8, Duration.ofMinutes(10), clock);
    cache.put(ALICE, DK, key(6));
    cache.clear();

    assertThat(cache.size()).isZero();
    assertThat(cache.get(ALICE, DK)).isEmpty();
  }

  @Test
  void aBoundBelowOneOrANonPositiveTimeoutIsRefused() {
    assertThatThrownBy(() -> new DataKeyCache(0, Duration.ofMinutes(10), clock))
      .hasMessage("keynest.keyring.cache.max-entries must be at least 1");
    assertThatThrownBy(() -> new DataKeyCache(1, Duration.ZERO, clock))
      .hasMessage("keynest.keyring.cache.idle-timeout must be positive");
    assertThatThrownBy(() -> new DataKeyCache(1, Duration.ofSeconds(-1), clock))
      .hasMessage("keynest.keyring.cache.idle-timeout must be positive");
  }

  private static byte[] key(int fill) {
    byte[] key = new byte[32];
    Arrays.fill(key, (byte) fill);
    return key;
  }

  private static final class MutableClock extends Clock {
    private Instant now = Instant.parse("2026-12-11T12:00:00Z");

    void advance(Duration duration) {
      now = now.plus(duration);
    }

    @Override
    public ZoneOffset getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(java.time.ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return now;
    }
  }
}
