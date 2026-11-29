package dev.keynest.manager.auth;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "auth_sessions")
public class AuthSession {

  @Id
  private UUID id;

  @Column(name = "user_id", nullable = false)
  private UUID userId;

  @Column(name = "token_digest", nullable = false, unique = true, length = 64)
  private String tokenDigest;

  // Only BEARER is issuable. The reserved cookie namespace has no authentication path yet.
  @Column(name = "transport_kind", nullable = false, length = 16)
  private String transportKind = "BEARER";

  @Column(name = "expires_at", nullable = false)
  private Instant expiresAt;

  @Column(name = "created_at", nullable = false)
  private Instant createdAt;

  protected AuthSession() {
  }

  public AuthSession(UUID id, UUID userId, String tokenDigest, Instant expiresAt, Instant createdAt) {
    this.id = id;
    this.userId = userId;
    this.tokenDigest = tokenDigest;
    this.expiresAt = expiresAt;
    this.createdAt = createdAt;
  }

  public UUID getId() {
    return id;
  }

  public UUID getUserId() {
    return userId;
  }

  public String getTokenDigest() {
    return tokenDigest;
  }

  public Instant getExpiresAt() {
    return expiresAt;
  }

  public Instant getCreatedAt() {
    return createdAt;
  }

  public boolean isBearer() {
    return matchesTransport(SessionTransport.BEARER);
  }

  public boolean matchesTransport(SessionTransport transport) {
    return transport != null && transport.name().equals(transportKind);
  }

  public boolean isExpired(Instant now) {
    return !expiresAt.isAfter(now);
  }
}
