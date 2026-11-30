package dev.keynest.manager.auth;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.NotSerializableException;
import java.io.ObjectOutputStream;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Base64;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class BrowserSessionGrantTest {
  @Test
  void nothingUsableEscapesBeforeCommitOrAfterAnEarlyClose() {
    try (var grant = BrowserSessionGrant.create(UUID.randomUUID(), Clock.systemUTC())) {
      assertThat(refused(() -> grant.useCredential(value -> true))).isTrue();
      grant.committed();
      assertThat(refused(grant::session)).isTrue();
    }
  }

  @Test
  void committedCredentialIsCanonicalDigestBoundAndSingleDeliveryWithClearedCopy() {
    try (var grant = BrowserSessionGrant.create(UUID.randomUUID(), Clock.systemUTC())) {
      grant.committed();
      var metadata = grant.session();
      AtomicReference<char[]> observed = new AtomicReference<>();
      boolean valid = grant.useCredential(value -> {
        observed.set(value);
        byte[] decoded = Base64.getUrlDecoder().decode(new String(value));
        try {
          return value.length == 43 && decoded.length == 32
            && SessionTokenDigest.digest(new String(value)).equals(metadata.digest())
            && metadata.transport() == SessionTransport.BROWSER_COOKIE;
        } finally {
          Arrays.fill(decoded, (byte) 0);
        }
      });
      assertThat(valid).isTrue();
      assertThat(zero(observed.get())).isTrue();
      assertThat(refused(() -> grant.useCredential(value -> true))).isTrue();
    }
  }

  @Test
  void deliveryFailureIsCauseFreeAndClearsTemporaryAndOwnedBuffers() {
    String marker = UUID.randomUUID().toString();
    try (var grant = BrowserSessionGrant.create(UUID.randomUUID(), Clock.systemUTC())) {
      grant.committed();
      AtomicReference<char[]> observed = new AtomicReference<>();
      boolean fixed = false;
      try {
        grant.useCredential(value -> {
          observed.set(value);
          throw new IllegalStateException(marker);
        });
      } catch (RuntimeException failure) {
        fixed = "Browser session credential unavailable".equals(failure.getMessage()) && failure.getCause() == null;
      }
      assertThat(fixed && zero(observed.get())).isTrue();
      assertThat(refused(grant::session)).isTrue();
    }
  }

  @Test
  void closeIsIdempotentAndAbsoluteExpiryRefusesDelivery() {
    var clock = new MutableClock();
    try (var grant = BrowserSessionGrant.create(UUID.randomUUID(), clock)) {
      grant.committed();
      assertThat(grant.session().expiresAt().equals(clock.instant().plusSeconds(604800))).isTrue();
      clock.now = clock.now.plusSeconds(604800);
      assertThat(refused(() -> grant.useCredential(value -> true))).isTrue();
      grant.close();
      grant.close();
    }
  }

  @Test
  void grantAndMetadataDoNotExposeDefaultSerializationOrStringFields() throws Exception {
    try (var grant = BrowserSessionGrant.create(UUID.randomUUID(), Clock.systemUTC())) {
      grant.committed();
      assertThat(grant.toString().equals("BrowserSessionGrant[redacted]")).isTrue();
      boolean denied = false;
      try (var out = new ObjectOutputStream(new ByteArrayOutputStream())) {
        out.writeObject(grant);
      } catch (NotSerializableException expected) {
        denied = true;
      }
      assertThat(denied).isTrue();
      boolean safe;
      try {
        safe = "{}".equals(new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(grant));
      } catch (com.fasterxml.jackson.databind.exc.InvalidDefinitionException expected) {
        safe = true;
      }
      assertThat(safe).isTrue();
      try {
        safe = "{}".equals(tools.jackson.databind.json.JsonMapper.builder().build().writeValueAsString(grant));
      } catch (tools.jackson.databind.exc.InvalidDefinitionException expected) {
        safe = true;
      }
      assertThat(safe).isTrue();
    }
  }

  @Test
  void concurrentDeliveryHasExactlyOneBorrower() throws Exception {
    try (var grant = BrowserSessionGrant.create(UUID.randomUUID(), Clock.systemUTC());
      var workers = java.util.concurrent.Executors.newFixedThreadPool(2)) {
      grant.committed();
      var start = new java.util.concurrent.CountDownLatch(1);
      var copies = new java.util.concurrent.atomic.AtomicInteger();
      java.util.concurrent.Callable<Boolean> borrow = () -> {
        if (!start.await(10, java.util.concurrent.TimeUnit.SECONDS))
          throw new IllegalStateException("Coordination timed out");
        try {
          return grant.useCredential(value -> {
            copies.incrementAndGet();
            return true;
          });
        } catch (RuntimeException fixed) {
          return false;
        }
      };
      var first = workers.submit(borrow);
      var second = workers.submit(borrow);
      start.countDown();
      int delivered = (first.get(10, java.util.concurrent.TimeUnit.SECONDS) ? 1 : 0)
        + (second.get(10, java.util.concurrent.TimeUnit.SECONDS) ? 1 : 0);
      assertThat(delivered).isEqualTo(1);
      assertThat(copies.get()).isEqualTo(1);
      assertThat(refused(grant::session)).isTrue();
    }
  }

  private static boolean refused(Runnable work) {
    try {
      work.run();
      return false;
    } catch (RuntimeException failure) {
      return "Browser session credential unavailable".equals(failure.getMessage()) && failure.getCause() == null;
    }
  }
  static boolean zero(char[] value) {
    for (char c : value)
      if (c != 0)
        return false;
    return true;
  }
  static class MutableClock extends Clock {
    Instant now = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
    public Instant instant() {
      return now;
    }
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }
    public Clock withZone(ZoneId zone) {
      return this;
    }
  }
}
