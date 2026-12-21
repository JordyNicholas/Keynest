package dev.keynest.manager.api;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.server.ResponseStatusException;

/** Unregistered browser-control admission. A result is parsed context, never authentication or CSRF proof. */
final class BrowserHttpAdmission {
  enum Operation {
    BOOTSTRAP("POST", "bootstrap"), LOGIN("POST", "login"), LOGIN_SECOND_FACTOR("POST", "login/second-factor"), SESSION(
      "GET", "session"), LOGOUT("POST",
        "logout"), LOGOUT_ALL("POST", "logout-all"), PASSWORD("POST", "password"), CLEAR("POST", "clear"),
    /** ADR-0033 §2 */
    UNLOCK("POST", "unlock"),
    /** ADR-0034 §5 */
    PASSKEY_CHECK("POST", "passkey-check");
    final String method;
    final String path;
    Operation(String method, String suffix) {
      this.method = method;
      this.path = "/api/v1/browser/" + suffix;
    }
  }
  record Admitted(Operation operation, Optional<BrowserCredentialParser.Candidate> credential) {
    @Override
    public String toString() {
      return "BrowserAdmission[redacted]";
    }
  }
  private final String origin;

  /** Called only by future explicitly selected operator wiring; request headers never configure this value. */
  BrowserHttpAdmission(String origin) {
    try {
      URI uri = URI.create(origin);
      String host = uri.getHost();
      int port = uri.getPort();
      if (!"https".equals(uri.getScheme()) || host == null || uri.getRawUserInfo() != null
        || !uri.getRawPath().isEmpty() || uri.getRawQuery() != null || uri.getRawFragment() != null || port == 443
        || port == 0 || port < -1 || port > 65535 || host.endsWith(".")
        || !host.equals(host.toLowerCase(java.util.Locale.ROOT))
        || !origin.equals("https://" + host + (port == -1 ? "" : ":" + port)))
        throw new IllegalArgumentException();
      this.origin = origin;
    } catch (RuntimeException invalid) {
      throw new IllegalArgumentException("Canonical HTTPS browser origin required");
    }
  }

  Admitted admit(HttpServletRequest request) {
    if (request == null || request.getDispatcherType() != DispatcherType.REQUEST || request.isAsyncStarted()
      || request.getQueryString() != null)
      throw refused(400);
    String uri = request.getRequestURI(), context = request.getContextPath();
    if (uri == null || context == null || !uri.startsWith(context))
      throw refused(400);
    String path = uri.substring(context.length());
    Operation selected = null;
    for (Operation candidate : Operation.values())
      if (candidate.path.equals(path))
        selected = candidate;
    if (selected == null)
      throw refused(404);
    if (!selected.method.equals(request.getMethod()))
      throw refused(405);
    String presentedOrigin = single(request, "Origin", 512, selected != Operation.SESSION);
    if (presentedOrigin != null && !origin.equals(presentedOrigin))
      throw refused(403);
    String site = single(request, "Sec-Fetch-Site", 32, false);
    String mode = single(request, "Sec-Fetch-Mode", 32, false);
    String dest = single(request, "Sec-Fetch-Dest", 32, false);
    if ((site != null && !"same-origin".equals(site))
      || (mode != null && !"cors".equals(mode) && !"same-origin".equals(mode))
      || (dest != null && !"empty".equals(dest)) || single(request, "Sec-Fetch-User", 8, false) != null)
      throw refused(403);
    String browser = single(request, "X-Keynest-Browser", 8, false);
    boolean anonymousEntry = selected == Operation.BOOTSTRAP || selected == Operation.CLEAR;
    if ((anonymousEntry && browser == null) || (browser != null && !"1".equals(browser)))
      throw refused(403);
    single(request, BrowserCsrfComponents.HEADER, 512, false);
    if (single(request, "Content-Encoding", 32, false) != null)
      throw refused(415);
    String length = single(request, "Content-Length", 20, false);
    String transfer = single(request, "Transfer-Encoding", 32, false);
    if (length != null) {
      try {
        if (!length.matches("0|[1-9][0-9]*") || Long.parseLong(length) < 0)
          throw refused(400);
      } catch (RuntimeException invalid) {
        throw refused(400);
      }
    }
    if (transfer != null && (length != null || !"chunked".equalsIgnoreCase(transfer)))
      throw refused(400);
    String type = single(request, "Content-Type", 128, selected != Operation.SESSION);
    if (selected != Operation.SESSION)
      requireJson(type);
    if (selected == Operation.SESSION && (type != null || request.getContentLengthLong() > 0 || transfer != null))
      throw refused(400);
    List<String> authorization = fields(request, "Authorization", 1);
    List<String> cookies = fields(request, "Cookie", 4096);
    Optional<BrowserCredentialParser.Candidate> credential;
    try {
      credential = BrowserCredentialParser.parse(authorization, cookies);
    } catch (IllegalArgumentException invalid) {
      throw refused(400);
    }
    if (credential.isPresent() && credential.orElseThrow().channel() == BrowserCredentialParser.Channel.BEARER)
      throw refused(400);
    if (!anonymousEntry && credential.isEmpty())
      throw refused(401);
    // Both sign-in steps start from the bootstrap credential; every other operation needs the session cookie.
    if (!anonymousEntry && selected != Operation.LOGIN && selected != Operation.LOGIN_SECOND_FACTOR
      && credential.orElseThrow().channel() != BrowserCredentialParser.Channel.BROWSER_COOKIE)
      throw refused(401);
    return new Admitted(selected, credential);
  }

  static void requireJson(String type) {
    try {
      MediaType parsed = MediaType.parseMediaType(type);
      if (!MediaType.APPLICATION_JSON.equalsTypeAndSubtype(parsed)
        || parsed.getParameters().keySet().stream().anyMatch(key -> !"charset".equals(key))
        || (parsed.getCharset() != null && !java.nio.charset.StandardCharsets.UTF_8.equals(parsed.getCharset())))
        throw refused(415);
    } catch (RuntimeException invalid) {
      throw refused(415);
    }
  }
  private static String single(HttpServletRequest request, String name, int max, boolean required) {
    List<String> values = fields(request, name, 1);
    if (values.isEmpty()) {
      if (required)
        throw refused("Origin".equals(name) ? 403 : 415);
      return null;
    }
    String value = values.getFirst();
    if (value == null || value.isEmpty() || value.length() > max)
      throw refused(400);
    for (int i = 0; i < value.length(); i++)
      if (value.charAt(i) < 32 || value.charAt(i) > 126)
        throw refused(400);
    return value;
  }
  private static List<String> fields(HttpServletRequest request, String name, int max) {
    var values = new ArrayList<String>();
    var fields = request.getHeaders(name);
    if (fields == null)
      return values;
    while (fields.hasMoreElements()) {
      if (values.size() == max)
        throw refused(400);
      values.add(fields.nextElement());
    }
    return values;
  }
  private static ResponseStatusException refused(int status) {
    return new ResponseStatusException(HttpStatus.valueOf(status), "browser request refused");
  }
}
