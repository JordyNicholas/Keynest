package dev.keynest.manager.api;

import dev.keynest.manager.http.ApiPaths;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Map;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.server.PathContainer;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.ServletRequestPathUtils;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 30)
public class VerificationHttpFilter extends OncePerRequestFilter {
  private static final Map<PathPattern, Integer> PATHS = Map.of(pattern(ApiPaths.REGISTRATION_REQUEST), 4096,
    pattern(ApiPaths.REGISTRATION_ACTIVATE), 400 * 1024, pattern(ApiPaths.OWNER_VERIFICATION_REQUEST), 400 * 1024,
    pattern(ApiPaths.OWNER_VERIFICATION_CONFIRM), 4096);
  private static PathPattern pattern(String path) {
    return PathPatternParser.defaultInstance.parse(path);
  }
  @Override
  protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
    throws IOException, ServletException {
    PathContainer path = ServletRequestPathUtils.parseAndCache(request).pathWithinApplication();
    Integer bound = PATHS.entrySet().stream().filter(entry -> entry.getKey().matches(path)).map(Map.Entry::getValue)
      .findFirst().orElse(null);
    if (bound == null) {
      chain.doFilter(request, response);
      return;
    }
    response.setHeader("Cache-Control", "no-store");
    response.setHeader("Pragma", "no-cache");
    response.setHeader("Expires", "0");
    if (request.getContentLengthLong() > bound) {
      response.setStatus(413);
      response.setContentType("application/json");
      response.getWriter().write("{\"code\":\"REQUEST_TOO_LARGE\"}");
      return;
    }
    chain.doFilter(request, response);
  }
}
