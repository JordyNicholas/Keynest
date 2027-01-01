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

/** The Vault health report (ADR-0028) and the breach check (ADR-0045): no-store on every answer, rate-limit and authentication refusals included. */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 30)
public class VaultHealthHttpFilter extends OncePerRequestFilter {
  private static final List<PathPattern> PATHS = List.of(PathPatternParser.defaultInstance.parse(ApiPaths.VAULT_HEALTH),
    PathPatternParser.defaultInstance.parse(ApiPaths.VAULT_BREACH_CHECK));

  @Override
  protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
    throws IOException, ServletException {
    PathContainer path = ServletRequestPathUtils.parseAndCache(request).pathWithinApplication();
    if (PATHS.stream().anyMatch(pattern -> pattern.matches(path))) {
      response.setHeader("Cache-Control", "no-store");
      response.setHeader("Pragma", "no-cache");
      response.setHeader("Expires", "0");
      response.setHeader("X-Content-Type-Options", "nosniff");
    }
    chain.doFilter(request, response);
  }
}
