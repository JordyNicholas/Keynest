package dev.keynest.manager.api;

import dev.keynest.manager.auth.AuthService;
import dev.keynest.manager.auth.AuthenticatedSessionResolver;
import dev.keynest.manager.auth.csrf.BrowserCsrfState;
import dev.keynest.manager.config.BrowserSessionProperties;
import dev.keynest.manager.http.ApiPaths;
import dev.keynest.manager.http.ClientIpResolver;
import jakarta.servlet.DispatcherType;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.core.type.AnnotatedTypeMetadata;

/**
 * Rollback cleanup (#413 slice 5): with browser sessions disabled but the browser origin still configured, only
 * {@code POST /api/v1/browser/clear} is served, so browsers can drop leftover cookies before fresh bearer sign-in. It
 * issues nothing and grants no identity. Without a configured origin nothing is registered and the flag-off behaviour
 * is unchanged.
 */
@Configuration(proxyBeanMethods = false)
@Conditional(BrowserClearOnlyConfiguration.ClearOnly.class)
public class BrowserClearOnlyConfiguration {
  @Bean
  FilterRegistrationBean<BrowserLifecycleFilter> browserClearOnly(BrowserSessionProperties properties,
    BrowserCsrfState state, AuthenticatedSessionResolver sessions, AuthService accounts, ClientIpResolver clients) {
    BrowserHttpAdmission admission;
    try {
      admission = new BrowserHttpAdmission(properties.getOrigin());
    } catch (IllegalArgumentException invalid) {
      throw new IllegalStateException("keynest.browser-session.origin must be one canonical HTTPS origin "
        + "(scheme and host only, lower case, no default port) when it is configured for browser cookie cleanup");
    }
    var filter = new BrowserLifecycleFilter(admission, new BrowserCsrfComponents(state), null, sessions, accounts,
      clients);
    var registration = new FilterRegistrationBean<>(filter);
    registration.setName("browserClearOnly");
    // Exactly the clear route: every other browser path stays the unknown, default-denied route it is with the flag off.
    registration.addUrlPatterns(ApiPaths.BROWSER_CLEAR);
    registration.setDispatcherTypes(DispatcherType.REQUEST, DispatcherType.ASYNC, DispatcherType.ERROR);
    registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 45);
    return registration;
  }

  static final class ClearOnly implements Condition {
    @Override
    public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
      var environment = context.getEnvironment();
      String origin = environment.getProperty("keynest.browser-session.origin", "");
      return "false".equals(environment.getProperty("keynest.browser-session.enabled", "false")) && !origin.isBlank();
    }
  }
}
