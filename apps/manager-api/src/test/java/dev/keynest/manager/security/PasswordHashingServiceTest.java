package dev.keynest.manager.security;

import dev.keynest.seal.PasswordHasher;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PasswordHashingServiceTest {
  private static final PasswordHashingService.Work START = PasswordHashingService.Work.startup();

  @Test
  void hashAndVerifyShareCapacity() throws Exception {
    PasswordHasher hasher = mock(PasswordHasher.class);
    PasswordHashingService work = new PasswordHashingService(hasher, 1);
    CountDownLatch started = new CountDownLatch(1);
    CountDownLatch finish = new CountDownLatch(1);
    when(hasher.hashPassword(any(char[].class))).thenAnswer(call -> {
      started.countDown();
      assertThat(finish.await(5, TimeUnit.SECONDS)).isTrue();
      return "synthetic hash";
    });
    when(hasher.verifyPassword(any(char[].class), eq("synthetic hash"))).thenReturn(true);

    try (var worker = Executors.newSingleThreadExecutor()) {
      var inFlight = worker.submit(() -> work.hash(START, "synthetic password"));
      try {
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
        assertThatThrownBy(() -> work.verify(START, "synthetic password", "synthetic hash")).isInstanceOfSatisfying(
          ResponseStatusException.class,
          failure -> assertThat(failure.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE));
        char[] rejected = "synthetic password".toCharArray();
        assertThatThrownBy(() -> work.verifyAndClear(START, rejected, "synthetic hash"))
          .isInstanceOf(ResponseStatusException.class);
        assertThat(rejected).containsOnly('\0');
        char[] newPassword = "synthetic replacement".toCharArray();
        assertThatThrownBy(() -> work.hashAndClear(START, newPassword)).isInstanceOf(ResponseStatusException.class);
        assertThat(newPassword).containsOnly('\0');
        verify(hasher, never()).verifyPassword(any(char[].class), eq("synthetic hash"));
      } finally {
        finish.countDown();
      }
      assertThat(inFlight.get(5, TimeUnit.SECONDS)).isEqualTo("synthetic hash");
    }

    assertThat(work.verify(START, "synthetic password", "synthetic hash")).isTrue();
  }

  @Test
  void consumesOwnedPasswordBuffersOnSuccessAndProviderFailure() {
    PasswordHasher hasher = mock(PasswordHasher.class);
    PasswordHashingService work = new PasswordHashingService(hasher, 1);
    when(hasher.verifyPassword(any(char[].class), eq("synthetic hash"))).thenReturn(true);
    char[] password = "synthetic credential".toCharArray();
    assertThat(work.verifyAndClear(START, password, "synthetic hash")).isTrue();
    assertThat(password).containsOnly('\0');
    when(hasher.verifyPassword(any(char[].class), eq("synthetic hash"))).thenThrow(new IllegalStateException());
    char[] failed = "synthetic credential".toCharArray();
    assertThatThrownBy(() -> work.verifyAndClear(START, failed, "synthetic hash"))
      .isInstanceOf(IllegalStateException.class);
    assertThat(failed).containsOnly('\0');
  }

  @Test
  void newPasswordHashingConsumesOwnedBuffersOnSuccessAndFailure() {
    PasswordHasher hasher = mock(PasswordHasher.class);
    PasswordHashingService work = new PasswordHashingService(hasher, 1);
    when(hasher.hashPassword(any(char[].class))).thenReturn("synthetic hash").thenThrow(new IllegalStateException());
    char[] success = "synthetic replacement".toCharArray();
    assertThat(work.hashAndClear(START, success)).isEqualTo("synthetic hash");
    assertThat(success).containsOnly('\0');
    char[] failed = "synthetic replacement".toCharArray();
    assertThatThrownBy(() -> work.hashAndClear(START, failed)).isInstanceOf(IllegalStateException.class);
    assertThat(failed).containsOnly('\0');
  }

  @Test
  void releasesCapacityAfterFailure() {
    PasswordHasher hasher = mock(PasswordHasher.class);
    PasswordHashingService work = new PasswordHashingService(hasher, 1);
    when(hasher.hashPassword(any(char[].class))).thenThrow(new IllegalStateException("synthetic failure"));
    when(hasher.verifyPassword(any(char[].class), eq("synthetic hash"))).thenReturn(true);

    assertThatThrownBy(() -> work.hash(START, "synthetic password")).isInstanceOf(IllegalStateException.class);
    assertThat(work.verify(START, "synthetic password", "synthetic hash")).isTrue();
  }

  private static PasswordHasher blockingHasher(CountDownLatch started, CountDownLatch finish) {
    PasswordHasher hasher = mock(PasswordHasher.class);
    when(hasher.hashPassword(any(char[].class))).thenAnswer(call -> {
      started.countDown();
      assertThat(finish.await(5, TimeUnit.SECONDS)).isTrue();
      return "synthetic hash";
    });
    when(hasher.verifyPassword(any(char[].class), eq("synthetic hash"))).thenReturn(true);
    return hasher;
  }

  private static void busy(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
    assertThatThrownBy(call).isInstanceOfSatisfying(ResponseStatusException.class,
      failure -> assertThat(failure.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE));
  }

  @Test
  void anonymousWorkCannotTakeTheReservedSlotOrMoreThanItsPerClientShare() throws Exception {
    var started = new CountDownLatch(3);
    var finish = new CountDownLatch(1);
    var work = new PasswordHashingService(blockingHasher(started, finish), 4, 1, 1);
    var owner = PasswordHashingService.Work.owner(java.util.UUID.randomUUID());
    try (var pool = Executors.newFixedThreadPool(3)) {
      var a = pool.submit(() -> work.hash(PasswordHashingService.Work.anonymous("198.51.100.1"), "p"));
      var b = pool.submit(() -> work.hash(PasswordHashingService.Work.anonymous("198.51.100.2"), "p"));
      var c = pool.submit(() -> work.hash(PasswordHashingService.Work.anonymous("2001:db8:1:2::1"), "p"));
      try {
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
        // Three anonymous slots are taken; the fourth is reserved for signed-in work.
        busy(() -> work.verify(PasswordHashingService.Work.anonymous("198.51.100.3"), "p", "synthetic hash"));
        assertThat(work.verify(owner, "p", "synthetic hash")).isTrue();
      } finally {
        finish.countDown();
      }
      a.get(5, TimeUnit.SECONDS);
      b.get(5, TimeUnit.SECONDS);
      c.get(5, TimeUnit.SECONDS);
    }
  }

  @Test
  void oneClientHoldsOneSlotAndOneOwnerAtMostTwo() throws Exception {
    var started = new CountDownLatch(3);
    var finish = new CountDownLatch(1);
    var work = new PasswordHashingService(blockingHasher(started, finish), 5, 1, 1);
    var ownerId = java.util.UUID.randomUUID();
    try (var pool = Executors.newFixedThreadPool(3)) {
      var anonymous = pool.submit(() -> work.hash(PasswordHashingService.Work.anonymous("2001:db8:1:2::1"), "p"));
      var owned = pool.submit(() -> work.hash(PasswordHashingService.Work.owner(ownerId), "p"));
      var ownedAgain = pool.submit(() -> work.hash(PasswordHashingService.Work.owner(ownerId), "p"));
      try {
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
        // Same IPv6 /64 is the same client bucket.
        busy(() -> work.verify(PasswordHashingService.Work.anonymous("2001:db8:1:2::abcd"), "p", "synthetic hash"));
        busy(() -> work.verify(PasswordHashingService.Work.owner(ownerId), "p", "synthetic hash"));
        assertThat(work.verify(PasswordHashingService.Work.owner(java.util.UUID.randomUUID()), "p", "synthetic hash"))
          .isTrue();
        assertThat(work.verify(PasswordHashingService.Work.anonymous("198.51.100.9"), "p", "synthetic hash")).isTrue();
      } finally {
        finish.countDown();
      }
      anonymous.get(5, TimeUnit.SECONDS);
      owned.get(5, TimeUnit.SECONDS);
      ownedAgain.get(5, TimeUnit.SECONDS);
    }
    assertThat(work.verify(PasswordHashingService.Work.owner(ownerId), "p", "synthetic hash")).isTrue();
    assertThat(work.verify(PasswordHashingService.Work.anonymous("2001:db8:1:2::abcd"), "p", "synthetic hash"))
      .isTrue();
  }

  @Test
  void perClientCapZeroDisablesItAndSmallBudgetsKeepOneAnonymousSlot() throws Exception {
    var started = new CountDownLatch(2);
    var finish = new CountDownLatch(1);
    var uncapped = new PasswordHashingService(blockingHasher(started, finish), 3, 1, 0);
    try (var pool = Executors.newFixedThreadPool(2)) {
      var first = pool.submit(() -> uncapped.hash(PasswordHashingService.Work.anonymous("198.51.100.1"), "p"));
      var second = pool.submit(() -> uncapped.hash(PasswordHashingService.Work.anonymous("198.51.100.1"), "p"));
      try {
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
        busy(() -> uncapped.verify(PasswordHashingService.Work.anonymous("198.51.100.2"), "p", "synthetic hash"));
      } finally {
        finish.countDown();
      }
      first.get(5, TimeUnit.SECONDS);
      second.get(5, TimeUnit.SECONDS);
    }
    PasswordHasher hasher = mock(PasswordHasher.class);
    when(hasher.verifyPassword(any(char[].class), eq("synthetic hash"))).thenReturn(true);
    var single = new PasswordHashingService(hasher, 1, 1, 1);
    assertThat(single.verify(PasswordHashingService.Work.anonymous("198.51.100.1"), "p", "synthetic hash")).isTrue();
    assertThatThrownBy(() -> new PasswordHashingService(hasher, 4, -1, 1)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new PasswordHashingService(hasher, 4, 1, -1)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> PasswordHashingService.Work.owner(null)).isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> single.verify(null, "p", "synthetic hash")).isInstanceOf(NullPointerException.class);
  }

  @Test
  void unresolvedClientsShareOnlyTheAnonymousTotal() throws Exception {
    var started = new CountDownLatch(2);
    var finish = new CountDownLatch(1);
    var work = new PasswordHashingService(blockingHasher(started, finish), 3, 1, 1);
    try (var pool = Executors.newFixedThreadPool(2)) {
      var first = pool.submit(() -> work.hash(PasswordHashingService.Work.anonymous(null), "p"));
      var second = pool.submit(() -> work.hash(PasswordHashingService.Work.anonymous("unknown-peer"), "p"));
      try {
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
        busy(() -> work.verify(PasswordHashingService.Work.anonymous(null), "p", "synthetic hash"));
      } finally {
        finish.countDown();
      }
      first.get(5, TimeUnit.SECONDS);
      second.get(5, TimeUnit.SECONDS);
    }
  }

  @Test
  void slotsAreReleasedAfterProviderFailuresForEveryWorkKind() {
    PasswordHasher hasher = mock(PasswordHasher.class);
    when(hasher.verifyPassword(any(char[].class), eq("bad"))).thenThrow(new IllegalStateException());
    when(hasher.verifyPassword(any(char[].class), eq("synthetic hash"))).thenReturn(true);
    var work = new PasswordHashingService(hasher, 2, 1, 1);
    var owner = PasswordHashingService.Work.owner(java.util.UUID.randomUUID());
    var client = PasswordHashingService.Work.anonymous("198.51.100.1");
    for (int i = 0; i < 3; i++) {
      assertThatThrownBy(() -> work.verify(owner, "p", "bad")).isInstanceOf(IllegalStateException.class);
      assertThatThrownBy(() -> work.verify(client, "p", "bad")).isInstanceOf(IllegalStateException.class);
    }
    assertThat(work.verify(owner, "p", "synthetic hash")).isTrue();
    assertThat(work.verify(client, "p", "synthetic hash")).isTrue();
    assertThat(work.verify(START, "p", "synthetic hash")).isTrue();
    assertThat(owner.toString()).isEqualTo("Work[owner]");
    assertThat(client.toString()).isEqualTo("Work[anonymous]");
  }
}
