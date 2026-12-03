package dev.keynest.manager.api;

import dev.keynest.manager.http.ApiPaths;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Collections;
import java.util.List;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * With browser sessions enabled, requests outside the browser lifecycle routes must not carry ambiguous credentials
 * (#413, COOKIE_RUNTIME_CONTRACT "Operator selection and credentials"): duplicate or malformed recognized cookies,
 * a recognized cookie together with an Authorization header, or a recognized cookie on the bearer {@code /auth}
 * issuance and session routes are refused with a fixed HTTP 400 before authentication or any handler. Cookie authority
 * is still accepted nowhere outside {@code /api/v1/browser}; a lone cookie elsewhere is simply not a credential.
 */
final class BrowserCredentialBoundaryFilter extends OncePerRequestFilter {
  @Override
  protected boolean shouldNotFilter(HttpServletRequest request) {
    String path = path(request);
    return !path.startsWith(ApiPaths.API_V1 + "/") || path.startsWith(BrowserLifecycleFilter.PREFIX);
  }

  @Override
  protected boolean shouldNotFilterErrorDispatch() {
    return false;
  }

  @Override
  protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
    throws ServletException, IOException {
    boolean recognized;
    try {
      // Cookies only: duplicate/malformed recognized cookies throw. Authorization parsing stays with central
      // authentication, so bearer-only requests behave exactly as with the flag off.
      recognized = BrowserCredentialParser.parse(List.of(), Collections.list(request.getHeaders("Cookie"))).isPresent();
    } catch (IllegalArgumentException ambiguous) {
      refuse(response);
      return;
    }
    String path = path(request);
    if (recognized && (request.getHeaders("Authorization").hasMoreElements() || path.equals(ApiPaths.AUTH)
      || path.startsWith(ApiPaths.AUTH + "/"))) {
      refuse(response);
      return;
    }
    chain.doFilter(request, response);
  }

  private static String path(HttpServletRequest request) {
    String uri = request.getRequestURI(), context = request.getContextPath();
    return uri == null || context == null || !uri.startsWith(context) ? "" : uri.substring(context.length());
  }

  private static void refuse(HttpServletResponse response) throws IOException {
    response.setStatus(400);
    response.setHeader("Cache-Control", "no-store");
    response.setContentType("application/json");
    response.getWriter().write("{\"error\":\"ambiguous_credentials\"}");
  }
}
