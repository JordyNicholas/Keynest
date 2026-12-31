package dev.keynest.manager.api;

import dev.keynest.manager.config.RunTokenProperties;
import dev.keynest.manager.runtoken.RunTokens;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;

/**
 * ADR-0043 §4: the central filter's part for the one route that takes a run token. It lets a request on only with
 * exactly one Authorization header that has a run token's form, and never from a browser page. It proves nothing about
 * the token: that happens on each use, in the transaction that releases the secrets. It never sets a signed-in owner.
 */
final class RunTokenGate {
  private static final String PRESENTED = RunTokenGate.class.getName() + ".digest";
  private static final String BEARER = "Bearer ";
  private final RunTokenProperties properties;

  RunTokenGate(RunTokenProperties properties) {
    this.properties = properties;
  }

  void filter(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
    throws ServletException, IOException {
    response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
    response.setHeader(HttpHeaders.PRAGMA, "no-cache");
    // Whether browser sessions are on or off: a page's script must never read secrets with a token.
    if (request.getHeaders("Origin").hasMoreElements() || request.getHeaders("Sec-Fetch-Site").hasMoreElements()) {
      refuse(response, 403, "bearer_from_browser");
      return;
    }
    if (!properties.isEnabled()) {
      refuse(response, 404, "RUN_TOKENS_DISABLED");
      return;
    }
    Optional<byte[]> digest = digest(Collections.list(request.getHeaders(HttpHeaders.AUTHORIZATION)));
    if (digest.isEmpty()) {
      unauthenticated(response);
      return;
    }
    request.setAttribute(PRESENTED, digest.orElseThrow());
    try {
      chain.doFilter(request, response);
    } finally {
      clear(request);
    }
  }

  /** The digest of the run token this request presented, if the gate let it on. */
  static Optional<byte[]> presented(HttpServletRequest request) {
    return request.getAttribute(PRESENTED) instanceof byte[] digest ? Optional.of(digest) : Optional.empty();
  }

  static void clear(HttpServletRequest request) {
    request.removeAttribute(PRESENTED);
  }

  /** The one answer for every token that doesn't work, whatever the reason. */
  static void unauthenticated(HttpServletResponse response) throws IOException {
    refuse(response, 401, "authentication_required");
  }

  private static Optional<byte[]> digest(List<String> headers) {
    if (headers.size() != 1 || !headers.getFirst().startsWith(BEARER))
      return Optional.empty();
    return RunTokens.digestOf(headers.getFirst().substring(BEARER.length()));
  }

  private static void refuse(HttpServletResponse response, int status, String error) throws IOException {
    response.setStatus(status);
    response.setContentType(MediaType.APPLICATION_JSON_VALUE);
    response.getWriter().write("{\"error\":\"" + error + "\"}");
  }
}
