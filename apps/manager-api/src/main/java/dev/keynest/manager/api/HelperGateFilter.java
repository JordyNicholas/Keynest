package dev.keynest.manager.api;

import dev.keynest.manager.agentrun.AgentRunSwitch;
import dev.keynest.manager.config.RateLimitProperties;
import dev.keynest.manager.helper.Helpers;
import dev.keynest.manager.http.ApiPaths;
import dev.keynest.manager.http.ClientIpResolver;
import dev.keynest.manager.limits.RateLimitWindows;
import dev.keynest.manager.security.ClientBucket;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.server.PathContainer;
import org.springframework.stereotype.Component;
import org.springframework.web.cors.CorsUtils;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.ServletRequestPathUtils;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;

/**
 * The gate in front of every route of agent runs (ADR-0047 §6). With agent runs off, all of them answer 404. The helper's
 * own routes are never for a web page, and all but the one that takes a start code need exactly one Authorization header
 * with a helper's session and no cookie. The gate proves nothing about the session: that happens on each use, under the
 * owner's lock. {@link CentralAuthenticationFilter} lets what it found reach {@link RouteAccessCatalog.Access#HELPER}
 * routes and nothing else.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 36)
public class HelperGateFilter extends OncePerRequestFilter {
  static final int MAX_CODE_BYTES = 1024;
  /** Twenty tasks with long arguments fit. */
  static final int MAX_TASKS_BYTES = 512 * 1024;
  static final int PER_ADDRESS = 300;
  static final int PER_HELPER = 30;
  private static final String PRESENTED = HelperGateFilter.class.getName() + ".digest";
  private static final String BEARER = "Bearer ";
  private static final PathPattern EXCHANGE = PathPatternParser.defaultInstance.parse(ApiPaths.HELPER_SESSION);
  private static final List<PathPattern> HELPER = List.of(PathPatternParser.defaultInstance.parse(ApiPaths.HELPER),
    PathPatternParser.defaultInstance.parse(ApiPaths.HELPER + "/**"));
  private static final PathPattern ACCOUNT = PathPatternParser.defaultInstance
    .parse(ApiPaths.ACCOUNT_AGENT_RUNS + "/**");

  private final AgentRunSwitch runs;
  private final Helpers helpers;
  private final RateLimitProperties limits;
  private final RateLimitWindows windows;
  private final ClientIpResolver clients;

  public HelperGateFilter(AgentRunSwitch runs, Helpers helpers, RateLimitProperties limits, RateLimitWindows windows,
    ClientIpResolver clients) {
    this.runs = runs;
    this.helpers = helpers;
    this.limits = limits;
    this.windows = windows;
    this.clients = clients;
  }

  /** The digest of the helper session this request presented, if the gate let it on. */
  static Optional<byte[]> presented(HttpServletRequest request) {
    return request.getAttribute(PRESENTED) instanceof byte[] digest ? Optional.of(digest) : Optional.empty();
  }

  @Override
  protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
    throws ServletException, IOException {
    request.removeAttribute(PRESENTED);
    PathContainer path = ServletRequestPathUtils.parseAndCache(request).pathWithinApplication();
    boolean helper = HELPER.stream().anyMatch(pattern -> pattern.matches(path));
    if (!helper && !ACCOUNT.matches(path) || CorsUtils.isPreFlightRequest(request)
      || request.getDispatcherType() != DispatcherType.REQUEST) {
      chain.doFilter(request, response);
      return;
    }
    response.setHeader("Cache-Control", "no-store");
    response.setHeader("Pragma", "no-cache");
    response.setHeader("X-Content-Type-Options", "nosniff");
    if (!runs.enabled()) {
      refuse(response, 404, "agent_runs_off");
      return;
    }
    if (!helper) {
      chain.doFilter(request, response);
      return;
    }
    boolean exchange = EXCHANGE.matches(path);
    if (request.getContentLengthLong() > (exchange ? MAX_CODE_BYTES : MAX_TASKS_BYTES)) {
      refuse(response, 413, "request_too_large");
      return;
    }
    if (request.getHeaders("Origin").hasMoreElements() || request.getHeaders("Sec-Fetch-Site").hasMoreElements()) {
      refuse(response, 403, "helper_from_browser");
      return;
    }
    if (exchange)
      chain.doFilter(request, response);
    else
      session(request, response, chain);
  }

  private void session(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
    throws ServletException, IOException {
    if (over(response, "helper-address", ClientBucket.of(clients.resolve(request)), PER_ADDRESS))
      return;
    List<String> credentials = Collections.list(request.getHeaders("Authorization"));
    Optional<byte[]> digest = credentials.size() != 1 || !credentials.getFirst().startsWith(BEARER)
      || request.getHeaders("Cookie").hasMoreElements()
        ? Optional.empty()
        : Helpers.digestOf(credentials.getFirst().substring(BEARER.length()));
    Optional<Helpers.Caller> caller;
    try {
      caller = digest.flatMap(helpers::find);
    } catch (RuntimeException unavailable) {
      refuse(response, 503, "HELPER_FAILED");
      return;
    }
    if (caller.isEmpty()) {
      unauthenticated(response);
      return;
    }
    if (over(response, "helper", caller.orElseThrow().helper().toString(), PER_HELPER))
      return;
    request.setAttribute(PRESENTED, digest.orElseThrow());
    try {
      chain.doFilter(request, response);
    } finally {
      request.removeAttribute(PRESENTED);
    }
  }

  /** The one answer for every session that doesn't work, whatever the reason. */
  private static void unauthenticated(HttpServletResponse response) throws IOException {
    refuse(response, 401, "authentication_required");
  }

  private boolean over(HttpServletResponse response, String purpose, String value, int perMinute) throws IOException {
    if (!limits.isEnabled())
      return false;
    switch (windows.hit(purpose, value, perMinute)) {
      case ALLOWED -> {
        return false;
      }
      case LIMITED, FULL -> {
        response.setHeader("Retry-After", "60");
        refuse(response, 429, "rate_limit_exceeded");
      }
      case UNAVAILABLE -> {
        response.setHeader("Retry-After", "1");
        refuse(response, 503, "rate_limit_unavailable");
      }
    }
    return true;
  }

  private static void refuse(HttpServletResponse response, int status, String error) throws IOException {
    response.setStatus(status);
    response.setContentType("application/json");
    response.getWriter().write("{\"error\":\"" + error + "\"}");
  }
}
