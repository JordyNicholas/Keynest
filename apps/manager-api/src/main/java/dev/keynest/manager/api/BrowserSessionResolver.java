package dev.keynest.manager.api;

import dev.keynest.manager.auth.AuthenticatedSession;
import dev.keynest.manager.auth.AuthenticatedSessionResolver;
import dev.keynest.manager.auth.SessionTransport;
import java.util.Optional;

/** Unwired parser-to-lookup bridge. Origin, CSRF, routes and fresh locked mutation checks remain required. */
final class BrowserSessionResolver {
  private BrowserSessionResolver() {
  }

  static Optional<AuthenticatedSession> resolve(BrowserCredentialParser.Candidate candidate,
    AuthenticatedSessionResolver sessions) {
    if (candidate == null)
      return Optional.empty();
    return switch (candidate.channel()) {
      case BEARER -> sessions.resolve(candidate.digest(), SessionTransport.BEARER);
      case BROWSER_COOKIE -> sessions.resolve(candidate.digest(), SessionTransport.BROWSER_COOKIE);
      case BOOTSTRAP -> Optional.empty();
    };
  }
}
