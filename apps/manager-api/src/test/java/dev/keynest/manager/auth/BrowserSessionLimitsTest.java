package dev.keynest.manager.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;

/** ADR-0033 §2: browser session limits and their startup bounds. */
class BrowserSessionLimitsTest {
  @Test
  void expiryIsTheEarlierOfIdleAndLifetime() {
    var limits = new BrowserSessionLimits(Duration.ofMinutes(30), Duration.ofHours(12));
    var created = Instant.parse("2026-12-20T10:00:00Z");
    assertThat(limits.expiry(created, created)).isEqualTo(Instant.parse("2026-12-20T10:30:00Z"));
    assertThat(limits.expiry(created, Instant.parse("2026-12-20T15:00:00.700Z")))
      .isEqualTo(Instant.parse("2026-12-20T15:30:00Z"));
    assertThat(limits.expiry(created, Instant.parse("2026-12-20T21:50:00Z")))
      .isEqualTo(Instant.parse("2026-12-20T22:00:00Z"));
  }

  @Test
  void boundsAreCheckedAtStartup() {
    assertThat(new BrowserSessionLimits(Duration.ofMinutes(5), Duration.ofHours(1)).idle())
      .isEqualTo(Duration.ofMinutes(5));
    assertThat(new BrowserSessionLimits(Duration.ofHours(8), Duration.ofDays(7)).lifetime())
      .isEqualTo(Duration.ofDays(7));
    for (var idle : new Duration[]{null, Duration.ofMinutes(4), Duration.ofHours(9), Duration.ofMillis(30)})
      assertThatThrownBy(() -> new BrowserSessionLimits(idle, Duration.ofHours(12)))
        .isInstanceOf(IllegalStateException.class).hasMessageContaining("idle-timeout");
    for (var lifetime : new Duration[]{null, Duration.ofMinutes(59), Duration.ofDays(8)})
      assertThatThrownBy(() -> new BrowserSessionLimits(Duration.ofMinutes(30), lifetime))
        .isInstanceOf(IllegalStateException.class).hasMessageContaining("lifetime");
    assertThatThrownBy(() -> new BrowserSessionLimits(Duration.ofHours(8), Duration.ofHours(2)))
      .isInstanceOf(IllegalStateException.class).hasMessageContaining("shorter");
  }
}
