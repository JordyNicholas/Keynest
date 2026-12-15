package dev.keynest.manager.limits;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariConfig;
import dev.keynest.manager.auth.LoginAttemptLimiter;
import dev.keynest.manager.config.LoginThrottleProperties;
import dev.keynest.manager.keyring.LimitsKey;
import dev.keynest.manager.keyring.LimitsKeys;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** ADR-0027 §3: sign-in budgets and known clients shared by two API instances on one database. */
abstract class LoginBudgetsContract {
  static final String TARGET = "owner@example.test";

  private final LimitsKey key = LimitsKeys.random();
  private final List<LoginLimiterHarness> harnesses = new ArrayList<>();
  final LoginThrottleProperties properties = new LoginThrottleProperties();

  abstract HikariConfig database();

  @BeforeEach
  void emptyTables() {
    LoginLimiterHarness cleaner = instance();
    cleaner.jdbc().update("DELETE FROM login_budgets");
    cleaner.jdbc().update("DELETE FROM login_known_clients");
  }

  @AfterEach
  void closePools() {
    harnesses.forEach(LoginLimiterHarness::close);
  }

  @Test
  void twoInstancesTogetherAdmitExactlyTheFailureLimit() throws Exception {
    properties.setFailureLimit(3);
    LoginAttemptLimiter first = instance().limiter();
    LoginAttemptLimiter second = instance().limiter();
    AtomicInteger admitted = new AtomicInteger();
    AtomicInteger client = new AtomicInteger();
    CountDownLatch start = new CountDownLatch(1);
    try (var pool = Executors.newFixedThreadPool(16)) {
      List<Future<?>> tasks = new ArrayList<>();
      for (int thread = 0; thread < 16; thread++) {
        LoginAttemptLimiter limiter = thread % 2 == 0 ? first : second;
        tasks.add(pool.submit(() -> {
          assertThat(start.await(5, TimeUnit.SECONDS)).isTrue();
          for (int attempt = 0; attempt < 5; attempt++) {
            try (var admittedAttempt = limiter.begin(TARGET, "198.51.100." + client.incrementAndGet())) {
              admitted.incrementAndGet();
              admittedAttempt.failed();
            } catch (ResponseStatusException refused) {
              assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
            }
          }
          return null;
        }));
      }
      start.countDown();
      for (Future<?> task : tasks)
        task.get(30, TimeUnit.SECONDS);
    }
    assertThat(admitted.get()).isEqualTo(3);
    rejected(first, "203.0.113.1");
    rejected(second, "203.0.113.2");
  }

  @Test
  void aCooldownStartedOnOneInstanceRefusesOnTheOther() {
    properties.setFailureLimit(2);
    LoginLimiterHarness first = instance();
    LoginLimiterHarness second = instance();
    fail(first.limiter(), "198.51.100.1");
    fail(second.limiter(), "198.51.100.2");
    assertThat(rejected(first.limiter(), "198.51.100.3").getHeaders().getFirst("Retry-After")).isEqualTo("30");
    first.advance(30);
    succeed(second.limiter(), "198.51.100.3");
  }

  @Test
  void aClientKnownOnOneInstanceIsKnownOnTheOther() {
    properties.setFailureLimit(1);
    LoginLimiterHarness first = instance();
    LoginLimiterHarness second = instance();
    succeed(first.limiter(), "192.0.2.10");
    fail(second.limiter(), "198.51.100.1");
    rejected(first.limiter(), "198.51.100.2");
    succeed(second.limiter(), "192.0.2.10");
  }

  @Test
  void anAttemptInFlightOnOneInstanceHoldsRoomOnTheOtherUntilItEnds() {
    properties.setFailureLimit(3);
    LoginLimiterHarness first = instance();
    LoginLimiterHarness second = instance();
    fail(first.limiter(), "198.51.100.1");
    fail(first.limiter(), "198.51.100.2");
    try (var held = first.limiter().begin(TARGET, "198.51.100.3")) {
      assertThat(rejected(second.limiter(), "198.51.100.4").getHeaders().getFirst("Retry-After")).isEqualTo("1");
    }
    // The aborted attempt gave its room back in the same window.
    succeed(second.limiter(), "198.51.100.4");
  }

  @Test
  void attemptsStillInFlightNeverStartTheCooldown() {
    properties.setFailureLimit(3);
    LoginLimiterHarness first = instance();
    LoginLimiterHarness second = instance();
    fail(first.limiter(), "198.51.100.1");
    try (var held = first.limiter().begin(TARGET, "198.51.100.2")) {
      // Two verified failures and one attempt in flight: below the limit of verified failures, so no cooldown.
      fail(second.limiter(), "198.51.100.3");
      held.close();
    }
    succeed(second.limiter(), "198.51.100.4");
    fail(second.limiter(), "198.51.100.5");
    assertThat(rejected(first.limiter(), "198.51.100.6").getHeaders().getFirst("Retry-After")).isEqualTo("30");
  }

  @Test
  void aKnownClientInFlightTakesNoRoomFromTheIdentity() {
    properties.setFailureLimit(2);
    LoginLimiterHarness first = instance();
    LoginLimiterHarness second = instance();
    succeed(first.limiter(), "192.0.2.10");
    fail(second.limiter(), "198.51.100.1");
    try (var owner = first.limiter().begin(TARGET, "192.0.2.10")) {
      fail(second.limiter(), "198.51.100.2");
      rejected(second.limiter(), "198.51.100.3");
      owner.succeeded();
    }
    succeed(second.limiter(), "192.0.2.10");
  }

  @Test
  void aSuccessRefundsItsAttemptAndLeavesNoRows() {
    LoginLimiterHarness instance = instance();
    succeed(instance.limiter(), LoginAttemptLimiter.UNKNOWN_CLIENT);
    try (var attempt = instance.limiter().begin(TARGET, "198.51.100.1")) {
      // Aborted: no verdict.
    }
    assertThat(instance.jdbc().queryForObject("SELECT COUNT(*) FROM login_budgets", Long.class)).isZero();
  }

  @Test
  void storedKeysAreKeyedDigestsAndNeverTheIdentifierOrAddress() {
    LoginLimiterHarness instance = instance();
    succeed(instance.limiter(), "192.0.2.10");
    fail(instance.limiter(), "198.51.100.1");
    List<byte[]> keys = new ArrayList<>(
      instance.jdbc().queryForList("SELECT budget_key FROM login_budgets", byte[].class));
    keys.addAll(instance.jdbc().queryForList("SELECT pair_key FROM login_known_clients", byte[].class));
    keys.addAll(instance.jdbc().queryForList("SELECT identity_key FROM login_known_clients", byte[].class));
    assertThat(keys).hasSizeGreaterThanOrEqualTo(4);
    for (byte[] stored : keys) {
      assertThat(stored).hasSize(32);
      assertThat(new String(stored, StandardCharsets.ISO_8859_1)).doesNotContain("owner", "example", "198.51", "192.0");
    }
  }

  @Test
  void cleanupRemovesFinishedBudgetsAndExpiredMarkersAndKeepsCooldowns() {
    properties.setFailureLimit(1);
    properties.setKnownClientTtlSeconds(100);
    LoginLimiterHarness instance = instance();
    succeed(instance.limiter(), "192.0.2.10");
    try (var attempt = instance.limiter().begin("other@example.test", "198.51.100.9")) {
      attempt.failed();
    }
    instance.advance(60);
    try (var attempt = instance.limiter().begin("third@example.test", "198.51.100.8")) {
      attempt.failed();
    }
    // other's cooldown (30 s) and window have ended; third's cooldown has not; the marker has 40 s left.
    assertThat(instance.budgets().removeExpired(1)).isEqualTo(2);
    assertThat(instance.jdbc().queryForObject("SELECT COUNT(*) FROM login_budgets", Long.class)).isEqualTo(2);
    assertThat(instance.jdbc().queryForObject("SELECT COUNT(*) FROM login_known_clients", Long.class)).isEqualTo(1);
    instance.advance(40);
    assertThat(instance.budgets().removeExpired(1)).isEqualTo(3);
  }

  @Test
  void aBudgetTableBoundIsPerInstallation() {
    properties.setMaxEntries(1);
    LoginLimiterHarness first = instance();
    LoginLimiterHarness second = instance();
    fail(first.limiter(), "198.51.100.1");
    assertThatThrownBy(() -> second.limiter().begin("other@example.test", "198.51.100.2")).isInstanceOfSatisfying(
      ResponseStatusException.class,
      refused -> assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS));
  }

  LoginLimiterHarness instance() {
    LoginLimiterHarness harness = new LoginLimiterHarness(database(), properties, key);
    harnesses.add(harness);
    return harness;
  }

  private static void succeed(LoginAttemptLimiter limiter, String client) {
    try (var attempt = limiter.begin(TARGET, client)) {
      attempt.succeeded();
    }
  }

  private static void fail(LoginAttemptLimiter limiter, String client) {
    try (var attempt = limiter.begin(TARGET, client)) {
      attempt.failed();
    }
  }

  private static ResponseStatusException rejected(LoginAttemptLimiter limiter, String client) {
    try (var unexpected = limiter.begin(TARGET, client)) {
      throw new AssertionError("Admission should be refused");
    } catch (ResponseStatusException refused) {
      assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
      return refused;
    }
  }
}
