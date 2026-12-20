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
 * with a CSRF header; a lone cookie elsewhere is simply not a credential. A bearer used or requested from a browser
 * page is refused with a fixed HTTP 403 (ADR-0033 §1).
 */
final class BrowserCredentialBoundaryFilter extends OncePerRequestFilter {
  // Matched like routing does (decoded, path parameters ignored), so encoded or ";x" variants cannot slip past.
  private static final PathPattern API = PathPatternParser.defaultInstance.parse(ApiPaths.API_V1 + "/**");
  private static final PathPattern BROWSER = PathPatternParser.defaultInstance.parse(ApiPaths.BROWSER + "/**");
  private static final PathPattern AUTH = PathPatternParser.defaultInstance.parse(ApiPaths.AUTH + "/**");
  /** The routes that return a new bearer to an anonymous caller (ADR-0033 §1). */
  private static final List<PathPattern> BEARER_ISSUANCE = List.of(
    PathPatternParser.defaultInstance.parse(ApiPaths.AUTH_LOGIN),
    PathPatternParser.defaultInstance.parse(ApiPaths.AUTH_LOGIN_SECOND_FACTOR));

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
    boolean bearer = request.getHeaders("Authorization").hasMoreElements();
    if (recognized && (bearer || AUTH.matches(path))) {
      refuse(response);
      return;
    }
    // ADR-0033 §1: with browser sessions on, a page uses the HttpOnly cookie only. A request that carries a bearer, or
    // asks for one, from a browser page (Origin or Fetch Metadata, which a page's script cannot remove) is refused, so
    // an injected script cannot turn a password it reads into a token it carries away. Scripts and other non-browser
    // clients send neither header and keep the bearer.
    if ((bearer || BEARER_ISSUANCE.stream().anyMatch(pattern -> pattern.matches(path))) && fromBrowserPage(request)) {
      response.setStatus(403);
      response.setHeader("Cache-Control", "no-store");
      response.setContentType("application/json");
      response.getWriter().write("{\"error\":\"bearer_from_browser\"}");
      return;
    }
    chain.doFilter(request, response);
  }

  /** Every current browser sends Origin or Fetch Metadata on a script's request; scripts and curl send neither. */
  private static boolean fromBrowserPage(HttpServletRequest request) {
    if (request.getHeaders("Origin").hasMoreElements())
      return true;
    var names = request.getHeaderNames();
    while (names != null && names.hasMoreElements())
      if (names.nextElement().regionMatches(true, 0, "Sec-Fetch-", 0, 10))
        return true;
    return false;
  }

  private static void refuse(HttpServletResponse response) throws IOException {
    response.setStatus(400);
    response.setHeader("Cache-Control", "no-store");
    response.setContentType("application/json");
    response.getWriter().write("{\"error\":\"ambiguous_credentials\"}");
  }
}
