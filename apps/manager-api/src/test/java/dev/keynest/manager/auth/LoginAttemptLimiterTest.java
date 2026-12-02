package dev.keynest.manager.auth;

import dev.keynest.manager.config.LoginThrottleProperties;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import static org.assertj.core.api.Assertions.*;

class LoginAttemptLimiterTest {
  private final AtomicLong now = new AtomicLong();

  private LoginAttemptLimiter limiter(int failures, int entries) {
    var settings = new LoginThrottleProperties();
    settings.setFailureLimit(failures);
    settings.setMaxEntries(entries);
    return new LoginAttemptLimiter(settings, now::get);
  }

  @Test
  void cooldownStartsAtThresholdAndRejectedRequestsNeverExtendIt() {
    var limiter = limiter(2, 10);
    fail(limiter, "target");
    fail(limiter, "target");
    assertThat(rejected(limiter, "target").getHeaders().getFirst("Retry-After")).isEqualTo("30");
    now.addAndGet(TimeUnit.SECONDS.toNanos(29));
    assertThat(rejected(limiter, "target").getHeaders().getFirst("Retry-After")).isEqualTo("1");
    now.addAndGet(TimeUnit.SECONDS.toNanos(1));
    try (var attempt = limiter.begin("target")) {
      attempt.succeeded();
    }
    fail(limiter, "target");
    try (var attempt = limiter.begin("target")) {
      attempt.succeeded();
    }
  }

  @Test
  void observationWindowExpiresAndSuccessKeepsTheIdentityCountForUnknownClients() {
    var limiter = limiter(2, 10);
    fail(limiter, "target");
    now.addAndGet(TimeUnit.SECONDS.toNanos(60));
    fail(limiter, "target");
    try (var attempt = limiter.begin("target")) {
      attempt.succeeded();
    }
    // Success cleared the pair but not the identity count (#395), so one more failure starts the cooldown.
    fail(limiter, "target");
    rejected(limiter, "target");
    now.addAndGet(TimeUnit.SECONDS.toNanos(30));
    try (var attempt = limiter.begin("target")) {
      attempt.succeeded();
    }
  }

  @Test
  void abortedWorkReleasesCapacityWithoutCountingOrErasingPriorFailures() {
    var limiter = limiter(2, 1);
    try (var attempt = limiter.begin("aborted")) {
      /* Infrastructure exception/cancellation. */ }
    fail(limiter, "target");
    try (var attempt = limiter.begin("target")) {
    }
    fail(limiter, "target");
    rejected(limiter, "target");
    rejected(limiter, "other");
    now.addAndGet(TimeUnit.SECONDS.toNanos(30));
    try (var attempt = limiter.begin("other")) {
      attempt.succeeded();
    }
  }

  @Test
  void activeEntriesCannotExpireOrBeEvictedAndCompletionIsIdempotent() {
    var limiter = limiter(1, 1);
    var active = limiter.begin("target");
    now.addAndGet(TimeUnit.HOURS.toNanos(2));
    rejected(limiter, "target");
    rejected(limiter, "other");
    active.failed();
    active.succeeded();
    active.close();
    rejected(limiter, "target");
    now.addAndGet(TimeUnit.SECONDS.toNanos(30));
    try (var attempt = limiter.begin("target")) {
      attempt.succeeded();
    }
    // A stale completed permit must not remove a later entry for the same key.
    fail(limiter, "target");
    active.close();
    rejected(limiter, "target");
  }

  @Test
  void aFullTableFailsClosedThenReclaimsExpiredInactiveEntries() {
    var limiter = limiter(2, 1);
    fail(limiter, "target");
    assertThat(rejected(limiter, "other").getHeaders().getFirst("Cache-Control")).isEqualTo("no-store");
    now.addAndGet(TimeUnit.SECONDS.toNanos(60));
    try (var attempt = limiter.begin("other")) {
      attempt.succeeded();
    }
    try (var attempt = limiter.begin("target")) {
      attempt.succeeded();
    }
  }

  @Test
  void cooldownIsNotBypassedWhenTheObservationWindowExpiresFirst() {
    var settings = new LoginThrottleProperties();
    settings.setFailureLimit(1);
    settings.setWindowSeconds(1);
    var limiter = new LoginAttemptLimiter(settings, now::get);
    fail(limiter, "target");
    now.addAndGet(TimeUnit.SECONDS.toNanos(2));
    rejected(limiter, "target");
    now.addAndGet(TimeUnit.SECONDS.toNanos(28));
    try (var attempt = limiter.begin("target")) {
      attempt.succeeded();
    }
  }

  @Test
  void onlyOneConcurrentAttemptCanReserveAnIdentifier() throws Exception {
    var limiter = limiter(5, 100);
    var admitted = new AtomicInteger();
    var ready = new CountDownLatch(16);
    var start = new CountDownLatch(1);
    var denied = new CountDownLatch(15);
    var release = new CountDownLatch(1);
    try (var pool = Executors.newFixedThreadPool(16)) {
      var tasks = new ArrayList<Future<?>>();
      for (int i = 0; i < 16; i++)
        tasks.add(pool.submit(() -> {
          ready.countDown();
          assertThat(start.await(5, TimeUnit.SECONDS)).isTrue();
          try (var attempt = limiter.begin("target")) {
            admitted.incrementAndGet();
            assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
            attempt.failed();
          } catch (ResponseStatusException failure) {
            assertThat(failure.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
            denied.countDown();
          }
          return null;
        }));
      try {
        assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
        start.countDown();
        assertThat(denied.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(admitted.get()).isEqualTo(1);
      } finally {
        start.countDown();
        release.countDown();
      }
      for (var task : tasks)
        task.get(5, TimeUnit.SECONDS);
    }
    try (var attempt = limiter.begin("target")) {
      attempt.succeeded();
    }
  }

  @Test
  void monotonicWrapAndBackwardTestClockDoNotPrematurelyExpireEntries() {
    var limiter = limiter(1, 2);
    now.set(Long.MAX_VALUE - TimeUnit.SECONDS.toNanos(1));
    fail(limiter, "target");
    now.addAndGet(TimeUnit.SECONDS.toNanos(2));
    rejected(limiter, "target");
    now.addAndGet(TimeUnit.SECONDS.toNanos(28));
    try (var attempt = limiter.begin("target")) {
      attempt.succeeded();
    }
    now.set(TimeUnit.SECONDS.toNanos(100));
    fail(limiter, "target");
    now.set(TimeUnit.SECONDS.toNanos(99));
    rejected(limiter, "target");
  }

  @Test
  void invalidSettingsAndOversizedIdentifiersAreRefusedWithoutAReservation() {
    List<Consumer<LoginThrottleProperties>> invalid = List.of(p -> p.setFailureLimit(0), p -> p.setFailureLimit(101),
      p -> p.setWindowSeconds(0), p -> p.setWindowSeconds(3601), p -> p.setCooldownSeconds(0),
      p -> p.setCooldownSeconds(3601), p -> p.setMaxEntries(0), p -> p.setMaxEntries(100001));
    for (var change : invalid) {
      var settings = new LoginThrottleProperties();
      change.accept(settings);
      assertThatThrownBy(() -> new LoginAttemptLimiter(settings)).isInstanceOf(IllegalArgumentException.class);
    }
    var limiter = limiter(1, 1);
    for (String identifier : new String[]{null, " ", "x".repeat(321)}) {
      assertThatThrownBy(() -> limiter.begin(identifier)).isInstanceOf(IllegalArgumentException.class);
    }
    try (var attempt = limiter.begin("target")) {
      attempt.succeeded();
    }
  }

  @Test
  void aKnownNetworkKeepsSigningInWhileTheIdentityCoolsDownForUnknownNetworks() {
    var limiter = limiter(2, 10);
    succeed(limiter, "target", "192.0.2.10");
    fail(limiter, "target", "198.51.100.1");
    fail(limiter, "target", "198.51.100.2");
    rejected(limiter, "target", "198.51.100.1");
    rejected(limiter, "target", "203.0.113.9");
    succeed(limiter, "target", "192.0.2.10");
    rejected(limiter, "target", LoginAttemptLimiter.UNKNOWN_CLIENT);
    try (var attempt = limiter.begin("other", "198.51.100.1")) {
      attempt.succeeded();
    }
  }

  @Test
  void knownNetworkFailuresCountTowardTheIdentityAndTheirOwnPair() {
    var limiter = limiter(2, 10);
    succeed(limiter, "target", "192.0.2.10");
    fail(limiter, "target", "192.0.2.10");
    fail(limiter, "target", "198.51.100.1");
    rejected(limiter, "target", "203.0.113.9");
    fail(limiter, "target", "192.0.2.10");
    rejected(limiter, "target", "192.0.2.10");
    now.addAndGet(TimeUnit.SECONDS.toNanos(30));
    succeed(limiter, "target", "192.0.2.10");
  }

  @Test
  void successClearsOnlyItsPairAndNeverTheIdentityCount() {
    var limiter = limiter(2, 10);
    fail(limiter, "target", "198.51.100.1");
    succeed(limiter, "target", "192.0.2.10");
    fail(limiter, "target", "198.51.100.2");
    rejected(limiter, "target", "203.0.113.9");
    succeed(limiter, "target", "192.0.2.10");
  }

  @Test
  void knownMarkersExpireAndAreCappedPerIdentity() {
    var settings = new LoginThrottleProperties();
    settings.setFailureLimit(1);
    settings.setKnownClientTtlSeconds(100);
    var limiter = new LoginAttemptLimiter(settings, now::get);
    for (int i = 0; i <= LoginAttemptLimiter.MAX_MARKERS_PER_IDENTITY; i++)
      succeed(limiter, "target", "192.0.2." + i);
    fail(limiter, "target", "198.51.100.1");
    rejected(limiter, "target", "192.0.2.0");
    succeed(limiter, "target", "192.0.2.1");
    now.addAndGet(TimeUnit.SECONDS.toNanos(100));
    fail(limiter, "target", "198.51.100.2");
    rejected(limiter, "target", "192.0.2.1");
  }

  @Test
  void unresolvedClientsNeverBecomeKnownAndDisabledMarkersAreNeverKept() {
    var limiter = limiter(1, 10);
    succeed(limiter, "target", LoginAttemptLimiter.UNKNOWN_CLIENT);
    succeed(limiter, "target", null);
    fail(limiter, "target", "198.51.100.1");
    rejected(limiter, "target", LoginAttemptLimiter.UNKNOWN_CLIENT);
    var settings = new LoginThrottleProperties();
    settings.setFailureLimit(1);
    settings.setKnownClientTtlSeconds(0);
    var disabled = new LoginAttemptLimiter(settings, now::get);
    succeed(disabled, "target", "192.0.2.10");
    fail(disabled, "target", "198.51.100.1");
    rejected(disabled, "target", "192.0.2.10");
  }

  @Test
  void unknownNetworksShareOneInFlightPermitAndKnownNetworksKeepTheOther() {
    var limiter = limiter(5, 10);
    succeed(limiter, "target", "192.0.2.10");
    succeed(limiter, "target", "192.0.2.11");
    try (var unknown = limiter.begin("target", "198.51.100.1")) {
      rejected(limiter, "target", "198.51.100.2");
      rejected(limiter, "target", "198.51.100.1");
      try (var known = limiter.begin("target", "192.0.2.10")) {
        rejected(limiter, "target", "192.0.2.11");
        known.succeeded();
      }
      unknown.failed();
    }
    succeed(limiter, "target", "198.51.100.2");
  }

  @Test
  void ipv6ClientsAreBucketedByTheirSlash64() {
    assertThat(LoginAttemptLimiter.bucket("2001:db8:1:2:3:4:5:6"))
      .isEqualTo(LoginAttemptLimiter.bucket("2001:db8:1:2:ffff::1"));
    assertThat(LoginAttemptLimiter.bucket("2001:db8:1:2::1"))
      .isNotEqualTo(LoginAttemptLimiter.bucket("2001:db8:1:3::1"));
    assertThat(LoginAttemptLimiter.bucket("198.51.100.1")).isEqualTo("198.51.100.1");
    assertThat(LoginAttemptLimiter.bucket(null)).isEqualTo(LoginAttemptLimiter.UNKNOWN_CLIENT);
    assertThat(LoginAttemptLimiter.bucket(" ")).isEqualTo(LoginAttemptLimiter.UNKNOWN_CLIENT);
    var limiter = limiter(1, 10);
    succeed(limiter, "target", "2001:db8:1:2::1");
    fail(limiter, "target", "198.51.100.1");
    succeed(limiter, "target", "2001:db8:1:2::abcd");
    rejected(limiter, "target", "2001:db8:1:3::1");
  }

  @Test
  void nonLiteralClientValuesNeverReachNameResolution() {
    for (String value : new String[]{"localhost:80", "zz:example.com", "fe80::1%eth0", "foo:bar", ".:1", "..::", ".:",
      "1:2:3:4:5:6:7:8:9:10:11:12:13:14:15:16:17:18:19"})
      assertThat(LoginAttemptLimiter.bucket(value)).isEqualTo(LoginAttemptLimiter.UNKNOWN_CLIENT);
    assertThat(LoginAttemptLimiter.bucket("::ffff:198.51.100.7")).isEqualTo("198.51.100.7");
  }

  @Test
  void anElapsedCooldownEndsEvenWhileAKnownAttemptIsInFlight() {
    var limiter = limiter(1, 10);
    succeed(limiter, "target", "192.0.2.10");
    fail(limiter, "target", "198.51.100.1");
    rejected(limiter, "target", "198.51.100.2");
    try (var known = limiter.begin("target", "192.0.2.10")) {
      now.addAndGet(TimeUnit.SECONDS.toNanos(30));
      fail(limiter, "target", "198.51.100.2");
      rejected(limiter, "target", "198.51.100.3");
      known.succeeded();
    }
  }

  @Test
  void aFullMarkerTableStillReplacesAnIdentitysOldestMarker() {
    var settings = new LoginThrottleProperties();
    settings.setFailureLimit(1);
    settings.setMaxKnownClients(LoginAttemptLimiter.MAX_MARKERS_PER_IDENTITY);
    var limiter = new LoginAttemptLimiter(settings, now::get);
    for (int i = 0; i < LoginAttemptLimiter.MAX_MARKERS_PER_IDENTITY; i++)
      succeed(limiter, "target", "192.0.2." + i);
    succeed(limiter, "target", "192.0.2.100");
    fail(limiter, "target", "198.51.100.1");
    succeed(limiter, "target", "192.0.2.100");
    rejected(limiter, "target", "192.0.2.0");
  }

  @Test
  void fullTablesRefuseNewUnknownClientsButAdmitKnownOnes() {
    var limiter = limiter(2, 1);
    succeed(limiter, "target", "192.0.2.10");
    fail(limiter, "filler", "198.51.100.1");
    rejected(limiter, "target", "198.51.100.2");
    succeed(limiter, "target", "192.0.2.10");
  }

  @Test
  void aFullMarkerTableStopsAddingMarkersButNeverRefusesSignIn() {
    var settings = new LoginThrottleProperties();
    settings.setFailureLimit(1);
    settings.setMaxKnownClients(1);
    var limiter = new LoginAttemptLimiter(settings, now::get);
    succeed(limiter, "first", "192.0.2.10");
    succeed(limiter, "second", "192.0.2.11");
    fail(limiter, "second", "198.51.100.1");
    rejected(limiter, "second", "192.0.2.11");
    fail(limiter, "first", "198.51.100.1");
    succeed(limiter, "first", "192.0.2.10");
  }

  @Test
  void invalidKnownClientSettingsAreRefused() {
    List<Consumer<LoginThrottleProperties>> invalid = List.of(p -> p.setKnownClientTtlSeconds(-1),
      p -> p.setKnownClientTtlSeconds(7_776_001), p -> p.setMaxKnownClients(0), p -> p.setMaxKnownClients(100_001));
    for (var change : invalid) {
      var settings = new LoginThrottleProperties();
      change.accept(settings);
      assertThatThrownBy(() -> new LoginAttemptLimiter(settings)).isInstanceOf(IllegalArgumentException.class);
    }
  }

  private static void succeed(LoginAttemptLimiter limiter, String identifier, String client) {
    try (var attempt = limiter.begin(identifier, client)) {
      attempt.succeeded();
    }
  }

  private static void fail(LoginAttemptLimiter limiter, String identifier, String client) {
    try (var attempt = limiter.begin(identifier, client)) {
      attempt.failed();
    }
  }

  private static ResponseStatusException rejected(LoginAttemptLimiter limiter, String identifier, String client) {
    try (var unexpected = limiter.begin(identifier, client)) {
      throw new AssertionError("Admission should be refused");
    } catch (ResponseStatusException failure) {
      assertThat(failure.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
      return failure;
    }
  }

  private static void fail(LoginAttemptLimiter limiter, String identifier) {
    try (var attempt = limiter.begin(identifier)) {
      attempt.failed();
    }
  }

  private static ResponseStatusException rejected(LoginAttemptLimiter limiter, String identifier) {
    try (var unexpected = limiter.begin(identifier)) {
      throw new AssertionError("Admission should be refused");
    } catch (ResponseStatusException failure) {
      assertThat(failure.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
      assertThat(failure.getReason()).isEqualTo("Sign-in is temporarily unavailable. Try again later.");
      return failure;
    }
  }
}
