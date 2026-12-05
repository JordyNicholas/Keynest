package dev.keynest.manager.api;

import dev.keynest.manager.http.ApiPaths;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Collections;
import java.util.List;
import org.springframework.http.server.PathContainer;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.ServletRequestPathUtils;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;

/**
 * With browser sessions enabled, requests outside the browser lifecycle routes must not carry ambiguous credentials
 * (#413, COOKIE_RUNTIME_CONTRACT "Operator selection and credentials"): duplicate or malformed recognized cookies,
 * a recognized cookie together with an Authorization header, or a recognized cookie on the bearer {@code /auth}
 * issuance and session routes are refused with a fixed HTTP 400 before authentication or any handler. Cookie authority
 * outside {@code /api/v1/browser} exists only on the routes {@link RouteAccessCatalog} marks cookie-eligible, and only
 * with a CSRF header; a lone cookie elsewhere is simply not a credential.
 */
final class BrowserCredentialBoundaryFilter extends OncePerRequestFilter {
  // Matched like routing does (decoded, path parameters ignored), so encoded or ";x" variants cannot slip past.
  private static final PathPattern API = PathPatternParser.defaultInstance.parse(ApiPaths.API_V1 + "/**");
  private static final PathPattern BROWSER = PathPatternParser.defaultInstance.parse(ApiPaths.BROWSER + "/**");
  private static final PathPattern AUTH = PathPatternParser.defaultInstance.parse(ApiPaths.AUTH + "/**");

  @Override
  protected boolean shouldNotFilter(HttpServletRequest request) {
    PathContainer path = ServletRequestPathUtils.parseAndCache(request).pathWithinApplication();
    return !API.matches(path) || BROWSER.matches(path);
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
    PathContainer path = ServletRequestPathUtils.parseAndCache(request).pathWithinApplication();
    if (recognized && (request.getHeaders("Authorization").hasMoreElements() || AUTH.matches(path))) {
      refuse(response);
      return;
    }
    chain.doFilter(request, response);
  }

  private static void refuse(HttpServletResponse response) throws IOException {
    response.setStatus(400);
    response.setHeader("Cache-Control", "no-store");
    response.setContentType("application/json");
    response.getWriter().write("{\"error\":\"ambiguous_credentials\"}");
  }
}
