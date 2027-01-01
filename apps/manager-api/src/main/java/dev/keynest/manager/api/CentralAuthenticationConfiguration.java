package dev.keynest.manager.api;

import dev.keynest.manager.auth.AuthService;
import dev.keynest.manager.config.RunTokenProperties;
import jakarta.servlet.DispatcherType;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.filter.CorsFilter;
import org.springframework.web.servlet.handler.MappedInterceptor;

@Configuration
public class CentralAuthenticationConfiguration {
  private final CentralAuthenticationInterceptor authentication;
  public CentralAuthenticationConfiguration(CentralAuthenticationInterceptor authentication) {
    this.authentication = authentication;
  }

  @Bean
  FilterRegistrationBean<CorsFilter> apiCors(@Qualifier("apiCorsConfiguration") CorsConfigurationSource source) {
    var registration = new FilterRegistrationBean<>(new CorsFilter(source));
    registration.addUrlPatterns("/*");
    registration.setAsyncSupported(true);
    registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 25);
    return registration;
  }

  @Bean
  FilterRegistrationBean<CentralAuthenticationFilter> centralAuthentication(AuthService auth,
    RouteAccessCatalog catalog, ObjectProvider<BrowserCookieAuthority> cookies, RunTokenProperties runTokens) {
    var registration = new FilterRegistrationBean<>(
      new CentralAuthenticationFilter(auth, catalog, cookies.getIfAvailable(), new RunTokenGate(runTokens)));
    registration.addUrlPatterns("/*");
    registration.setAsyncSupported(true);
    registration.setDispatcherTypes(DispatcherType.REQUEST, DispatcherType.ASYNC);
    registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 50);
    return registration;
  }

  @Bean
  MappedInterceptor applicationHandlerAccess() {
    // Discovered by framework HandlerMappings too, not just MVC Java-config mappings.
    return new MappedInterceptor(new String[]{"/**"}, authentication);
  }
}
