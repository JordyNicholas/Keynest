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
 * Second factor (ADR-0029): no-store on every answer, rate-limit and authentication refusals included, because setup
 * answers carry the secret and confirm answers the recovery codes. Over-long bodies stop here.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 30)
public class SecondFactorHttpFilter extends OncePerRequestFilter {
  private static final PathPattern AI_KEYS = PathPatternParser.defaultInstance.parse(ApiPaths.ACCOUNT_AI_KEYS + "/**");
  private static final List<PathPattern> PATHS = List.of(
    PathPatternParser.defaultInstance.parse(ApiPaths.ACCOUNT_SECOND_FACTOR),
    PathPatternParser.defaultInstance.parse(ApiPaths.ACCOUNT_SECOND_FACTOR + "/**"),
    PathPatternParser.defaultInstance.parse(ApiPaths.AUTH_LOGIN_SECOND_FACTOR),
    // ADR-0034: passkey routes answer with options and challenges; the same no-store and size limit.
    PathPatternParser.defaultInstance.parse(ApiPaths.ACCOUNT_PASSKEYS),
    PathPatternParser.defaultInstance.parse(ApiPaths.ACCOUNT_PASSKEYS + "/**"),
    // ADR-0041: saved AI provider keys; the confirmation takes the password, a code or a passkey.
    PathPatternParser.defaultInstance.parse(ApiPaths.ACCOUNT_AI_KEYS), AI_KEYS);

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
    if (request.getContentLengthLong() > SecondFactorController.MAX_BYTES) {
      response.setStatus(413);
      response.setContentType("application/json");
      response.getWriter()
        .write(AI_KEYS.matches(path)
          ? "{\"error\":\"AI_KEY_REQUEST_TOO_LARGE\"}"
          : "{\"code\":\"SECOND_FACTOR_REQUEST_TOO_LARGE\"}");
      return;
    }
    chain.doFilter(request, response);
  }
}
