package dev.keynest.manager.config;

import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * Fails startup unless {@code keynest.browser-session.enabled} is exactly {@code true} or {@code false} (#413) once
 * {@link BrowserSessionModeResolver} has turned the {@code auto} default into one of them (D20). Spring would bind
 * values such as {@code 1}, {@code on} or {@code TRUE} differently in the property object and the route condition, so
 * an ambiguous value must not silently leave the mode in an unexpected state. The maintenance delay must
 * be an ISO-8601 duration between one second and one hour.
 */
@Component
public final class BrowserSessionSelectionValidator {
  public BrowserSessionSelectionValidator(Environment environment) {
    String raw = environment.getProperty("keynest.browser-session.enabled", "false");
    if (raw.equals("auto"))
      throw new IllegalStateException("keynest.browser-session.enabled=auto was not resolved at startup");
    if (!raw.equals("true") && !raw.equals("false"))
      throw new IllegalStateException("keynest.browser-session.enabled must be exactly true, false or auto");
    // A bare number would be read as milliseconds by the scheduler and contend for the shared gate row.
    String delay = environment.getProperty("keynest.browser-session.maintenance-delay", "PT30S");
    java.time.Duration parsed;
    try {
      parsed = java.time.Duration.parse(delay);
    } catch (RuntimeException invalid) {
      parsed = null;
    }
    if (parsed == null || parsed.compareTo(java.time.Duration.ofSeconds(1)) < 0
      || parsed.compareTo(java.time.Duration.ofHours(1)) > 0)
      throw new IllegalStateException(
        "keynest.browser-session.maintenance-delay must be an ISO-8601 duration from PT1S to PT1H, such as PT30S");
  }
}
