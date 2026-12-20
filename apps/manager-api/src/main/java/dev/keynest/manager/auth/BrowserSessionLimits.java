package dev.keynest.manager.auth;

import dev.keynest.manager.config.BrowserSessionProperties;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * How long a browser cookie session lives (ADR-0033 §2): it ends after {@code idle} without an owner request and after
 * {@code lifetime} in all, whichever comes first. The stored expiry is always the earlier of the two, so every existing
 * expiry check (central authentication, owner password proof, in-transaction rechecks, cleanup) enforces both without
 * change. Bearer sessions for non-browser clients keep their seven days. Bounds are checked at startup.
 */
@Component
public final class BrowserSessionLimits {
  static final Duration MIN_IDLE = Duration.ofMinutes(5);
  static final Duration MAX_IDLE = Duration.ofHours(8);
  static final Duration MIN_LIFETIME = Duration.ofHours(1);
  static final Duration MAX_LIFETIME = Duration.ofDays(7);
  /** An owner request moves the expiry only when it gains at least this much, so a busy page writes once a minute. */
  static final Duration EXTEND_STEP = Duration.ofSeconds(60);

  private final Duration idle;
  private final Duration lifetime;

  @Autowired
  public BrowserSessionLimits(BrowserSessionProperties properties) {
    this(properties.getIdleTimeout(), properties.getLifetime());
  }

  BrowserSessionLimits(Duration idle, Duration lifetime) {
    if (idle == null || idle.compareTo(MIN_IDLE) < 0 || idle.compareTo(MAX_IDLE) > 0)
      throw new IllegalStateException(
        "keynest.browser-session.idle-timeout must be from 5 minutes to 8 hours, such as 30m");
    if (lifetime == null || lifetime.compareTo(MIN_LIFETIME) < 0 || lifetime.compareTo(MAX_LIFETIME) > 0)
      throw new IllegalStateException("keynest.browser-session.lifetime must be from 1 hour to 7 days, such as 12h");
    if (lifetime.compareTo(idle) < 0)
      throw new IllegalStateException(
        "keynest.browser-session.lifetime must not be shorter than keynest.browser-session.idle-timeout");
    this.idle = idle;
    this.lifetime = lifetime;
  }

  /** The expiry of a session created at {@code created} whose owner last acted at {@code now}. */
  Instant expiry(Instant created, Instant now) {
    var idleEnd = now.plus(idle).truncatedTo(ChronoUnit.SECONDS);
    var end = created.plus(lifetime).truncatedTo(ChronoUnit.SECONDS);
    return idleEnd.isBefore(end) ? idleEnd : end;
  }

  Duration idle() {
    return idle;
  }

  Duration lifetime() {
    return lifetime;
  }
}
