package dev.keynest.manager.auth;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/** Internal immutable lookup snapshot, never a public DTO or authorization for a later mutation. */
public final class AuthenticatedSession {
  private final UUID ownerId;
  private final String digest;
  private final Instant expiresAt;
  private final SessionTransport transport;

  AuthenticatedSession(UUID ownerId, String digest, Instant expiresAt, SessionTransport transport) {
    this.ownerId = Objects.requireNonNull(ownerId);
    this.digest = Objects.requireNonNull(digest);
    this.expiresAt = Objects.requireNonNull(expiresAt);
    this.transport = Objects.requireNonNull(transport);
  }

  public UUID ownerId() {
    return ownerId;
  }
  public String digest() {
    return digest;
  }
  public Instant expiresAt() {
    return expiresAt;
  }
  public SessionTransport transport() {
    return transport;
  }

  @Override
  public String toString() {
    return "AuthenticatedSession[redacted]";
  }
}
