package dev.keynest.manager.config;

import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * Fails startup unless {@code keynest.browser-session.enabled} is exactly {@code true} or {@code false} (#413). Spring
 * would bind values such as {@code 1}, {@code on} or {@code TRUE} differently in the property object and the route
 * condition, so an ambiguous value must not silently leave the mode in an unexpected state.
 */
@Component
public final class BrowserSessionSelectionValidator {
  public BrowserSessionSelectionValidator(Environment environment) {
    String raw = environment.getProperty("keynest.browser-session.enabled", "false");
    if (!raw.equals("true") && !raw.equals("false"))
      throw new IllegalStateException("keynest.browser-session.enabled must be exactly true or false");
  }
}
