package dev.keynest.manager.api;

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
  UrlBasedCorsConfigurationSource apiCorsConfiguration(CorsProperties corsProperties) {
    var configuration = new CorsConfiguration().applyPermitDefaultValues();
    configuration.setAllowedOrigins(corsProperties.getAllowedOrigins());
    configuration.setAllowedMethods(List.of("GET", "POST", "PUT", "DELETE", "OPTIONS"));
    configuration.setAllowedHeaders(List.of("*"));
    var source = new UrlBasedCorsConfigurationSource();
    source.registerCorsConfiguration(ApiPaths.API_PATTERN, configuration);
    return source;
  }
}
