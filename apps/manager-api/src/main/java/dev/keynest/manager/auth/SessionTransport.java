package dev.keynest.manager.auth;

/** Server-owned provenance, never selected by a request body. Cookie HTTP authentication remains unwired. */
public enum SessionTransport {
  BEARER, BROWSER_COOKIE
}
