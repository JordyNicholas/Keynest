package dev.keynest.manager.api;

import dev.keynest.manager.agent.AgentAddresses;
import dev.keynest.manager.agent.AgentCaller;
import dev.keynest.manager.agent.AgentConnections;
import dev.keynest.manager.config.RateLimitProperties;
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
 * The gate in front of every agent route (ADR-0044 §2). With agent tools off, all of them answer 404. At the MCP address
 * it decides, in this order: method, size, web page, the limit per network address, two credentials at once, the token,
 * and the limits per connection and owner. {@link AgentMcpController} adds the one per API instance. The caller it finds is an agent's connection, never an owner:
 * {@link CentralAuthenticationFilter} lets it reach {@link RouteAccessCatalog.Access#AGENT} routes and nothing else.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 35)
public class AgentGateFilter extends OncePerRequestFilter {
  static final int MAX_CALL_BYTES = 16 * 1024;
  static final int MAX_FORM_BYTES = 4 * 1024;
  static final int PER_ADDRESS = 300;
  static final int PER_CONNECTION = 60;
  static final int PER_OWNER = 120;
  private static final String CALLER = AgentGateFilter.class.getName() + ".caller";
  private static final PathPattern CALL = PathPatternParser.defaultInstance.parse(ApiPaths.MCP);
  private static final List<PathPattern> FORMS = List.of(PathPatternParser.defaultInstance.parse(ApiPaths.AGENTS_TOKEN),
    PathPatternParser.defaultInstance.parse(ApiPaths.AGENTS_REVOKE));
  private static final List<PathPattern> ALL = List.of(CALL,
    PathPatternParser.defaultInstance.parse(ApiPaths.MCP + "/**"),
    PathPatternParser.defaultInstance.parse(ApiPaths.AGENTS + "/**"),
    PathPatternParser.defaultInstance.parse(ApiPaths.ACCOUNT_AGENTS + "/**"),
    PathPatternParser.defaultInstance.parse(ApiPaths.AGENT_ISSUER_METADATA));

  private final AgentAddresses addresses;
  private final AgentConnections connections;
  private final RateLimitProperties limits;
  private final RateLimitWindows windows;
  private final ClientIpResolver clients;

  public AgentGateFilter(AgentAddresses addresses, AgentConnections connections, RateLimitProperties limits,
    RateLimitWindows windows, ClientIpResolver clients) {
    this.addresses = addresses;
    this.connections = connections;
    this.limits = limits;
    this.windows = windows;
    this.clients = clients;
  }

  /** The connected agent this filter found for the request, or {@code null}. */
  static AgentCaller caller(HttpServletRequest request) {
    return request.getAttribute(CALLER) instanceof AgentCaller caller ? caller : null;
  }

  @Override
  protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
    throws ServletException, IOException {
    request.removeAttribute(CALLER);
    PathContainer path = ServletRequestPathUtils.parseAndCache(request).pathWithinApplication();
    if (ALL.stream().noneMatch(pattern -> pattern.matches(path)) || CorsUtils.isPreFlightRequest(request)
      || request.getDispatcherType() != DispatcherType.REQUEST) {
      chain.doFilter(request, response);
      return;
    }
    if (!addresses.enabled()) {
      refuse(response, 404, "agent_tools_off");
      return;
    }
    boolean form = FORMS.stream().anyMatch(pattern -> pattern.matches(path));
    if (form && refusedByShape(request, response, MAX_FORM_BYTES))
      return;
    if (!CALL.matches(path)) {
      chain.doFilter(request, response);
      return;
    }
    if (!"POST".equals(request.getMethod())) {
      // Older agents try GET first and would read a 401 as a refused token.
      response.setHeader("Allow", "POST");
      refuse(response, 405, "method_not_allowed");
      return;
    }
    if (refusedByShape(request, response, MAX_CALL_BYTES)
      || over(response, "agent-address", ClientBucket.of(clients.resolve(request)), PER_ADDRESS))
      return;
    call(request, response, chain);
  }

  private void call(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
    throws ServletException, IOException {
    List<String> credentials = Collections.list(request.getHeaders("Authorization"));
    boolean cookie;
    try {
      cookie = BrowserCredentialParser.parse(List.of(), Collections.list(request.getHeaders("Cookie"))).isPresent();
    } catch (IllegalArgumentException ambiguous) {
      refuse(response, 400, "ambiguous_credentials");
      return;
    }
    if (credentials.size() > 1 || cookie && !credentials.isEmpty()) {
      refuse(response, 400, "ambiguous_credentials");
      return;
    }
    Optional<AgentCaller> found = credentials.isEmpty()
      ? Optional.empty()
      : connections.authenticate(token(credentials.getFirst()));
    if (found.isEmpty()) {
      response.setHeader("WWW-Authenticate", "Bearer resource_metadata=\"" + addresses.at(ApiPaths.MCP_METADATA)
        + "\", scope=\"" + AgentAddresses.SCOPE + "\"");
      refuse(response, 401, "authentication_required");
      return;
    }
    AgentCaller caller = found.orElseThrow();
    request.setAttribute(SecurityEventFilter.AGENT, caller);
    if (over(response, "agent-connection", caller.connectionId().toString(), PER_CONNECTION)
      || over(response, "agent-owner", caller.ownerId().toString(), PER_OWNER))
      return;
    try {
      request.setAttribute(CALLER, caller);
      chain.doFilter(request, response);
    } finally {
      request.removeAttribute(CALLER);
    }
  }

  /** Size as declared, then a request from a web page; a body without a declared size is bounded where it is read. */
  private static boolean refusedByShape(HttpServletRequest request, HttpServletResponse response, int maxBytes)
    throws IOException {
    if (request.getContentLengthLong() > maxBytes) {
      refuse(response, 413, "request_too_large");
      return true;
    }
    if (request.getHeaders("Origin").hasMoreElements() || request.getHeaders("Sec-Fetch-Site").hasMoreElements()) {
      refuse(response, 403, "agent_from_browser");
      return true;
    }
    return false;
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

  private static String token(String authorization) {
    return authorization.regionMatches(true, 0, "Bearer ", 0, 7) ? authorization.substring(7) : null;
  }

  private static void refuse(HttpServletResponse response, int status, String error) throws IOException {
    response.setStatus(status);
    response.setHeader("Cache-Control", "no-store");
    response.setHeader("Pragma", "no-cache");
    response.setContentType("application/json");
    response.getWriter().write("{\"error\":\"" + error + "\"}");
  }
}
