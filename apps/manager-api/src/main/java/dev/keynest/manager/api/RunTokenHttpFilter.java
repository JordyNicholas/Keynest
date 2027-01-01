package dev.keynest.manager.api;

import dev.keynest.manager.http.ApiPaths;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.List;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.server.PathContainer;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.ServletRequestPathUtils;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;

/**
 * Run tokens (ADR-0043): no-store on every answer, rate-limit and authentication refusals included, because one answer
 * holds a new token and another holds secrets. Over-long bodies stop here.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 30)
public class RunTokenHttpFilter extends OncePerRequestFilter {
  private static final List<PathPattern> PATHS = List.of(PathPatternParser.defaultInstance.parse(ApiPaths.RUN_SECRETS),
    PathPatternParser.defaultInstance.parse(ApiPaths.ACCOUNT_RUN_TOKENS),
    PathPatternParser.defaultInstance.parse(ApiPaths.ACCOUNT_RUN_TOKENS + "/**"));

  @Override
  protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
    throws IOException, ServletException {
    PathContainer path = ServletRequestPathUtils.parseAndCache(request).pathWithinApplication();
    if (PATHS.stream().noneMatch(pattern -> pattern.matches(path))) {
      chain.doFilter(request, response);
      return;
    }
    response.setHeader("Cache-Control", "no-store");
    response.setHeader("Pragma", "no-cache");
    response.setHeader("Expires", "0");
    response.setHeader("X-Content-Type-Options", "nosniff");
    if (request.getContentLengthLong() > RunTokenRequest.MAX_BYTES) {
      response.setStatus(413);
      response.setContentType("application/json");
      response.getWriter().write("{\"error\":\"RUN_TOKEN_REQUEST_TOO_LARGE\"}");
      return;
    }
    chain.doFilter(request, response);
  }
}
