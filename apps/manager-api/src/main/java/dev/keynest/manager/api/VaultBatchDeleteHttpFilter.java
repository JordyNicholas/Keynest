package dev.keynest.manager.api;

import dev.keynest.manager.http.ApiPaths;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.http.server.PathContainer;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.ServletRequestPathUtils;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;

/** Batch delete (#468): no-store on every answer, rate-limit and authentication refusals included. */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 30)
public class VaultBatchDeleteHttpFilter extends OncePerRequestFilter {
  private static final PathPattern PATH = PathPatternParser.defaultInstance.parse(ApiPaths.VAULT_BATCH_DELETE);
  /** ADR-0036 §3: deleting permanently reads the same body. */
  private static final PathPattern PERMANENT = PathPatternParser.defaultInstance
    .parse(ApiPaths.VAULT_RECENTLY_DELETED_DELETE);

  @Override
  protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
    throws IOException, ServletException {
    PathContainer path = ServletRequestPathUtils.parseAndCache(request).pathWithinApplication();
    if (!PATH.matches(path) && !PERMANENT.matches(path)) {
      chain.doFilter(request, response);
      return;
    }
    response.setHeader("Cache-Control", "no-store");
    response.setHeader("Pragma", "no-cache");
    response.setHeader("Expires", "0");
    response.setHeader("X-Content-Type-Options", "nosniff");
    if (request.getContentLengthLong() > VaultBatchDeleteRequest.MAX_BYTES) {
      response.setStatus(413);
      response.setContentType("application/json");
      response.getWriter().write("{\"code\":\"DELETE_REQUEST_TOO_LARGE\"}");
      return;
    }
    chain.doFilter(request, response);
  }
}
