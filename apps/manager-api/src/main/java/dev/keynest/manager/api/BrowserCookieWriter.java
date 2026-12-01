package dev.keynest.manager.api;

import dev.keynest.manager.auth.AuthenticatedSession;
import dev.keynest.manager.auth.BrowserSessionGrant;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Arrays;
import java.util.List;

/** Unregistered cookie boundary only. Servlet header strings cannot promise complete heap erasure. */
final class BrowserCookieWriter {
  private static final String FLAGS = "; Path=/; Secure; HttpOnly; SameSite=Lax";
  private BrowserCookieWriter() {
  }

  /** Takes ownership, including on precondition or header failure. No identity/body is serialized here. */
  static AuthenticatedSession session(HttpServletResponse response, BrowserSessionGrant grant) {
    try (grant) {
      ready(response);
      var metadata = grant.session();
      grant.useCredential(value -> {
        response.addHeader("Set-Cookie", BrowserCredentialParser.BOOTSTRAP_COOKIE + "=" + FLAGS + "; Max-Age=0");
        response.addHeader("Set-Cookie", BrowserCredentialParser.SESSION_COOKIE + "=" + new String(value) + FLAGS);
        return true;
      });
      return metadata;
    } catch (RuntimeException failure) {
      throw unavailable();
    }
  }

  /** Fresh server-generated bootstrap only. The caller's buffer is consumed on every exit. */
  static void bootstrap(HttpServletResponse response, char[] value, int remainingSeconds) {
    try {
      ready(response);
      if (value == null || value.length != 43 || remainingSeconds < 1 || remainingSeconds > 300)
        throw unavailable();
      String encoded = new String(value);
      BrowserCredentialParser.parse(List.of(), List.of(BrowserCredentialParser.BOOTSTRAP_COOKIE + "=" + encoded))
        .orElseThrow(BrowserCookieWriter::unavailable);
      response.addHeader("Set-Cookie",
        BrowserCredentialParser.BOOTSTRAP_COOKIE + "=" + encoded + FLAGS + "; Max-Age=" + remainingSeconds);
    } catch (RuntimeException failure) {
      throw unavailable();
    } finally {
      if (value != null)
        Arrays.fill(value, '\0');
    }
  }

  /** Call only after the required persisted lifecycle mutation, or reviewed compatible cleanup. */
  static void expire(HttpServletResponse response) {
    try {
      ready(response);
      for (String name : List.of(BrowserCredentialParser.BOOTSTRAP_COOKIE, BrowserCredentialParser.SESSION_COOKIE))
        response.addHeader("Set-Cookie", name + "=" + FLAGS + "; Max-Age=0");
    } catch (RuntimeException failure) {
      throw unavailable();
    }
  }
  private static void ready(HttpServletResponse response) {
    if (response == null || response.isCommitted())
      throw unavailable();
    response.setHeader("Cache-Control", "no-store");
    response.setHeader("Pragma", "no-cache");
    response.setHeader("Expires", "0");
  }
  private static IllegalStateException unavailable() {
    return new IllegalStateException("Browser cookie delivery unavailable");
  }
}
