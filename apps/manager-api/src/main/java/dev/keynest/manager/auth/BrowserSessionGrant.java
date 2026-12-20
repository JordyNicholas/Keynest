package dev.keynest.manager.auth;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.Base64;
import java.util.UUID;
import java.util.function.Function;

/** Internal, committed, single-delivery credential custody. Never serialize or return as a public DTO. */
public final class BrowserSessionGrant implements AutoCloseable {
  private static final SecureRandom RANDOM = new SecureRandom();
  private final Object custody = new Object();
  private final AuthenticatedSession session;
  private final char[] credential;
  private final Clock clock;
  private boolean committed;
  private boolean closed;

  private BrowserSessionGrant(AuthenticatedSession session, char[] credential, Clock clock) {
    this.session = session;
    this.credential = credential.clone();
    this.clock = clock;
  }

  static BrowserSessionGrant create(UUID owner, Clock clock) {
    var now = clock.instant().truncatedTo(ChronoUnit.SECONDS);
    return create(owner, clock, now.plus(7, ChronoUnit.DAYS));
  }

  /** A fresh session that expires at {@code expiry} (ADR-0033 §2: the browser session limits). */
  static BrowserSessionGrant create(UUID owner, Clock clock, java.time.Instant expiry) {
    byte[] bytes = new byte[32];
    char[] value = null;
    try {
      RANDOM.nextBytes(bytes);
      String encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
      value = encoded.toCharArray();
      var metadata = new AuthenticatedSession(owner, SessionTokenDigest.digest(encoded), expiry,
        SessionTransport.BROWSER_COOKIE);
      return new BrowserSessionGrant(metadata, value, clock);
    } finally {
      Arrays.fill(bytes, (byte) 0);
      if (value != null)
        Arrays.fill(value, '\0');
    }
  }

  // Only the issuing transaction can access pre-commit metadata or release a committed grant.
  AuthenticatedSession binding() {
    return session;
  }
  void committed() {
    synchronized (custody) {
      committed = true;
    }
  }

  public AuthenticatedSession session() {
    synchronized (custody) {
      requireUsable();
      return session;
    }
  }

  /** A future cookie writer gets a temporary copy exactly once. Both owned buffers clear on every exit. */
  public <T> T useCredential(Function<char[], T> receiver) {
    synchronized (custody) {
      requireUsable();
      char[] copy = credential.clone();
      try {
        return receiver.apply(copy);
      } catch (RuntimeException failure) {
        throw unavailable();
      } finally {
        Arrays.fill(copy, '\0');
        close();
      }
    }
  }

  private void requireUsable() {
    if (!committed || closed || !session.expiresAt().isAfter(clock.instant())) {
      close();
      throw unavailable();
    }
  }
  private static IllegalStateException unavailable() {
    return new IllegalStateException("Browser session credential unavailable");
  }
  @Override
  public void close() {
    synchronized (custody) {
      Arrays.fill(credential, '\0');
      closed = true;
    }
  }
  @Override
  public String toString() {
    return "BrowserSessionGrant[redacted]";
  }
}
