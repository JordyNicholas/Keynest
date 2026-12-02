package dev.keynest.manager.auth;

/** Receives the one-time setup token exactly once per process while first-owner bootstrap is open (ADR-0023). */
@FunctionalInterface
public interface BootstrapTokenAnnouncer {
  void announce(String token, long validMinutes);
}
