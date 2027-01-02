package dev.keynest.manager.api;

import dev.keynest.manager.http.ApiPaths;
import dev.keynest.manager.auth.AuthenticatedSession;
import dev.keynest.manager.auth.AuthService;
import dev.keynest.manager.auth.RequestOwner;
import dev.keynest.manager.auth.SessionTransport;
import dev.keynest.manager.auth.UserAccount;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Collections;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.web.cors.CorsUtils;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.util.ServletRequestPathUtils;

/** Primary API gate, after existing bounds/rate admission and before MVC binding. */
public class CentralAuthenticationFilter extends OncePerRequestFilter {
  static final String CHECKED = CentralAuthenticationFilter.class.getName() + ".checked";
  private final AuthService auth;
  private final RouteAccessCatalog catalog;
  private final BrowserCookieAuthority cookies;
  private final RunTokenGate runTokens;

  public CentralAuthenticationFilter(AuthService auth, RouteAccessCatalog catalog) {
    this(auth, catalog, null, null);
  }

  /**
   * {@code cookies} is present only when browser sessions are enabled (#413); without {@code runTokens} the run route
   * refuses every request.
   */
  CentralAuthenticationFilter(AuthService auth, RouteAccessCatalog catalog, BrowserCookieAuthority cookies,
    RunTokenGate runTokens) {
    this.runTokens = runTokens;
    this.auth = auth;
    this.catalog = catalog;
    this.cookies = cookies;
  }
  @Override
  protected boolean shouldNotFilterAsyncDispatch() {
    return false;
  }

  @Override
  protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
    throws ServletException, IOException {
    request.removeAttribute(CHECKED);
    RequestOwner.clear(request);
    RunTokenGate.clear(request);
    var path = ServletRequestPathUtils.parseAndCache(request).pathWithinApplication();
    if (!(path.value().equals("/api") || path.value().startsWith("/api/")) || CorsUtils.isPreFlightRequest(request)) {
      chain.doFilter(request, response);
      return;
    }
    var access = catalog.pathAccess(request.getMethod(), path);
    if (access == RouteAccessCatalog.Access.PUBLIC) {
      chain.doFilter(request, response);
      return;
    }
    if (access == RouteAccessCatalog.Access.RUN_TOKEN) {
      // ADR-0043 §4: decided apart from sessions, so a session never opens this route and a run token never signs in.
      if (runTokens == null)
        refuse(response, path.value());
      else
        runTokens.filter(request, response, chain);
      return;
    }
    if (access == RouteAccessCatalog.Access.AGENT) {
      // ADR-0044 §2: only AgentGateFilter, which ran before, can have set the caller. It never becomes an owner here.
      if (AgentGateFilter.caller(request) == null)
        refuse(response, path.value());
      else
        chain.doFilter(request, response);
      return;
    }
    if (access == RouteAccessCatalog.Access.HELPER) {
      // ADR-0047 §6: only HelperGateFilter, which ran before, can have set the session. It never becomes an owner here.
      if (HelperGateFilter.presented(request).isEmpty())
        refuse(response, path.value());
      else
        chain.doFilter(request, response);
      return;
    }
    var headers = Collections.list(request.getHeaders(HttpHeaders.AUTHORIZATION));
    if (access == RouteAccessCatalog.Access.OPTIONAL_BEARER && headers.isEmpty()) {
      // #413 slice 6: an optional-owner tool uses the browser session only when its CSRF header is sent; a cookie
      // alone stays anonymous, exactly as before. A wrong CSRF value is refused rather than silently ignored.
      if (cookies != null && request.getHeader(BrowserCsrfComponents.HEADER) != null
        && catalog.cookieAuthority(request.getMethod(), path)) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        response.setHeader(HttpHeaders.PRAGMA, "no-cache");
        var result = cookies.authenticate(request, response);
        if (result.outcome() == BrowserCookieAuthority.Outcome.REFUSED)
          return;
        if (result.outcome() == BrowserCookieAuthority.Outcome.AUTHENTICATED) {
          proceed(request, response, chain, result.account(), SessionTransport.BROWSER_COOKIE, result.session());
          return;
        }
      }
      chain.doFilter(request, response);
      return;
    }
    response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
    response.setHeader(HttpHeaders.PRAGMA, "no-cache");
    if (headers.isEmpty() && access == RouteAccessCatalog.Access.AUTHENTICATED && cookies != null
      && catalog.cookieAuthority(request.getMethod(), path)) {
      var result = cookies.authenticate(request, response);
      if (result.outcome() == BrowserCookieAuthority.Outcome.REFUSED)
        return; // Fixed CSRF refusal already written.
      if (result.outcome() == BrowserCookieAuthority.Outcome.AUTHENTICATED) {
        proceed(request, response, chain, result.account(), SessionTransport.BROWSER_COOKIE, result.session());
        return;
      }
      refuse(response, path.value());
      return;
    }
    if (headers.size() != 1) {
      refuse(response, path.value());
      return;
    }
    UserAccount owner;
    try {
      owner = auth.requireUser(headers.getFirst());
    } catch (ResponseStatusException failure) {
      if (failure.getStatusCode().value() != 401)
        throw failure;
      refuse(response, path.value());
      return;
    }
    proceed(request, response, chain, owner, SessionTransport.BEARER, null);
  }

  private static void proceed(HttpServletRequest request, HttpServletResponse response, FilterChain chain,
    UserAccount owner, SessionTransport transport, AuthenticatedSession session) throws ServletException, IOException {
    request.setAttribute(CHECKED, Boolean.TRUE);
    RequestOwner.set(request, owner, transport, session);
    // ADR-0027 §7: the security event of this signed-in request records its owner. Unlike the owner, this ID outlives
    // the chain so the outer event filter can read it; that filter removes it.
    if (owner != null)
      request.setAttribute(SecurityEventFilter.ACTOR, owner.getId());
    try {
      chain.doFilter(request, response);
    } finally {
      request.removeAttribute(CHECKED);
      RequestOwner.clear(request);
    }
  }

  private static void refuse(HttpServletResponse response, String path) throws IOException {
    response.setStatus(401);
    response.setContentType(MediaType.APPLICATION_JSON_VALUE);
    if (path.startsWith(ApiPaths.VAULT_EXPORTS + "/"))
      response.getWriter().write("{\"code\":\"EXPORT_SESSION_REQUIRED\"}");
    else if (path.startsWith(ApiPaths.VAULT_RESTORES + "/"))
      response.getWriter().write("{\"code\":\"RESTORE_SESSION_REQUIRED\"}");
    else if (path.equals(ApiPaths.VAULT_BATCH_DELETE) || path.equals(ApiPaths.VAULT_RECENTLY_DELETED_DELETE))
      response.getWriter().write("{\"code\":\"DELETE_SESSION_REQUIRED\"}");
    else
      response.getWriter().write("{\"error\":\"authentication_required\"}");
  }
}
