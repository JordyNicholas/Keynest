package dev.keynest.manager.auth;

import java.time.Instant;
import java.util.UUID;

/** Test-classpath-only access to the existing internal snapshot/row constructors. Never packaged as a factory. */
public final class ExportSessionFixture {
  private ExportSessionFixture() {
  }
  public static AuthenticatedSession snapshot(UUID owner, String digest, Instant expires, SessionTransport transport) {
    return new AuthenticatedSession(owner, digest, expires, transport);
  }
  public static AuthSession row(UUID id, UUID owner, String digest, Instant expires, Instant created) {
    return AuthSession.browserCookie(id, owner, digest, expires, created);
  }
}
