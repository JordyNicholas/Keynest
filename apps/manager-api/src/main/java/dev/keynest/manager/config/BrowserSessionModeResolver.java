package dev.keynest.manager.config;

import java.util.Map;
import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

/**
 * Resolves {@code keynest.browser-session.enabled=auto}, the default since D20 (T02), before any route condition or the
 * startup revocation reads it: browser sessions are on when {@code keynest.browser-session.origin} is set and off when
 * it is blank. An explicit {@code true} or {@code false} is kept as given, so a rollback (false, with the origin kept
 * for the clear route) still works. Only the operator's configuration selects the mode; request headers never do. Runs
 * after the application's configuration files are loaded; any other value is left for the startup validator to refuse.
 */
public final class BrowserSessionModeResolver implements EnvironmentPostProcessor, Ordered {
  static final String ENABLED = "keynest.browser-session.enabled";
  static final String ORIGIN = "keynest.browser-session.origin";
  static final String AUTO = "auto";
  static final String SOURCE = "keynestBrowserSessionMode";

  @Override
  public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
    resolve(environment);
  }

  @Override
  public int getOrder() {
    return Ordered.LOWEST_PRECEDENCE;
  }

  static void resolve(ConfigurableEnvironment environment) {
    if (!AUTO.equals(environment.getProperty(ENABLED)))
      return;
    boolean originSet = !environment.getProperty(ORIGIN, "").isBlank();
    environment.getPropertySources()
      .addFirst(new MapPropertySource(SOURCE, Map.of(ENABLED, Boolean.toString(originSet))));
  }
}
