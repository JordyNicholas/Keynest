package dev.keynest.manager.api;

import dev.keynest.manager.http.ApiPaths;
import dev.keynest.manager.http.ClientIpResolver;
import dev.keynest.manager.config.RateLimitProperties;
import dev.keynest.manager.limits.RateLimitWindows;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpMethod;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.MediaType;
import org.springframework.http.server.PathContainer;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.ServletRequestPathUtils;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;

import java.io.IOException;
import java.util.List;

/**
 * Fixed-window rate limits for {@link ApiPaths#RATE_LIMITED_POSTS}, shared by every API instance (ADR-0027 §2, see
 * {@link RateLimitWindows}). Over the limit, or a new client while the table is full, gets {@code 429}; when the
 * limits cannot be checked the request gets {@code 503}, never an unlimited pass.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 40)
public class RateLimitFilter extends OncePerRequestFilter {

  private static final List<PathPattern> RATE_LIMITED_PATHS = ApiPaths.RATE_LIMITED_POSTS.stream()
    .map(PathPatternParser.defaultInstance::parse).toList();

  private final RateLimitProperties properties;
  private final ClientIpResolver clientIpResolver;
  private final RateLimitWindows windows;

  public RateLimitFilter(RateLimitProperties properties, ClientIpResolver clientIpResolver, RateLimitWindows windows) {
    if (properties.getLimit() < 1 || properties.getWindowSeconds() < 1 || properties.getMaxEntries() < 1) {
      throw new IllegalStateException("rate-limit limit, window-seconds and max-entries must be positive");
    }
    this.properties = properties;
    this.clientIpResolver = clientIpResolver;
    this.windows = windows;
  }

  @Override
  protected boolean shouldNotFilter(HttpServletRequest request) {
    return !properties.isEnabled() || !HttpMethod.POST.matches(request.getMethod());
  }

  @Override
  protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
    throws ServletException, IOException {
    PathContainer path = ServletRequestPathUtils.parseAndCache(request).pathWithinApplication();
    PathPattern route = RATE_LIMITED_PATHS.stream().filter(pattern -> pattern.matches(path)).findFirst().orElse(null);
    if (route == null) {
      filterChain.doFilter(request, response);
      return;
    }

    switch (windows.hit(route.getPatternString(), clientIpResolver.resolve(request))) {
      case ALLOWED -> filterChain.doFilter(request, response);
      case LIMITED, FULL -> reject(response);
      case UNAVAILABLE -> unavailable(response);
    }
  }

  private void reject(HttpServletResponse response) throws IOException {
    response.setStatus(429);
    response.setHeader("Retry-After", String.valueOf(properties.getWindowSeconds()));
    response.setContentType(MediaType.APPLICATION_JSON_VALUE);
    response.getWriter().write("{\"error\":\"rate_limit_exceeded\"}");
  }

  private static void unavailable(HttpServletResponse response) throws IOException {
    response.setStatus(503);
    response.setHeader("Retry-After", "1");
    response.setContentType(MediaType.APPLICATION_JSON_VALUE);
    response.getWriter().write("{\"error\":\"rate_limit_unavailable\"}");
  }
}
