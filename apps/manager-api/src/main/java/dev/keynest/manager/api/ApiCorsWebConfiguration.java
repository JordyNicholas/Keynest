package dev.keynest.manager.api;

import dev.keynest.manager.config.BrowserSessionProperties;
import dev.keynest.manager.config.CorsProperties;
import dev.keynest.manager.http.ApiPaths;
import java.util.List;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

/** CORS for the API routes; lives at the HTTP edge so {@code config} stays free of route types (#393). */
@Configuration
public class ApiCorsWebConfiguration {
  @Bean
  UrlBasedCorsConfigurationSource apiCorsConfiguration(CorsProperties corsProperties,
    BrowserSessionProperties browserSessions) {
    var source = new UrlBasedCorsConfigurationSource();
    // Registered first, so it wins over /api/**: browser lifecycle routes never get a cross-origin grant from the
    // general allow-list (#413). When enabled, only the configured origin is accepted, which covers a TLS-terminating
    // proxy where the API sees http while the browser sends its https Origin. Never with credentials.
    if (!browserSessions.isEnabled() && !browserSessions.getOrigin().isBlank()) {
      // Rollback (clear-only) mode: the same grant, for exactly the clear route, so cleanup also works behind a
      // TLS-terminating proxy. Registered before the wider browser entry, which denies every origin while disabled.
      var clear = new CorsConfiguration();
      clear.setAllowedOrigins(List.of(browserSessions.getOrigin()));
      clear.setAllowedMethods(List.of("POST"));
      clear.setAllowedHeaders(List.of("Content-Type", "X-Keynest-Browser"));
      clear.setAllowCredentials(false);
      source.registerCorsConfiguration(ApiPaths.BROWSER_CLEAR, clear);
    }
    var browser = new CorsConfiguration();
    if (browserSessions.isEnabled() && !browserSessions.getOrigin().isEmpty()) {
      browser.setAllowedOrigins(List.of(browserSessions.getOrigin()));
      browser.setAllowedMethods(List.of("GET", "POST"));
      browser.setAllowedHeaders(List.of("Content-Type", "X-Keynest-Browser", BrowserCsrfComponents.HEADER));
      browser.setAllowCredentials(false);
    }
    source.registerCorsConfiguration(ApiPaths.BROWSER + "/**", browser);
    var configuration = new CorsConfiguration().applyPermitDefaultValues();
    configuration.setAllowedOrigins(corsProperties.getAllowedOrigins());
    configuration.setAllowedMethods(List.of("GET", "POST", "PUT", "DELETE", "OPTIONS"));
    configuration.setAllowedHeaders(List.of("*"));
    source.registerCorsConfiguration(ApiPaths.API_PATTERN, configuration);
    return source;
  }
}
