package dev.keynest.manager.config;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Operator selection for same-origin browser cookie sessions (#413, COOKIE_RUNTIME_CONTRACT). On exactly when the
 * operator sets the origin, unless the flag says otherwise (D20, {@link BrowserSessionModeResolver}); when enabled the
 * origin must be one canonical HTTPS origin, validated at startup. Request headers never select the mode.
 */
@ConfigurationProperties(prefix = "keynest.browser-session")
public class BrowserSessionProperties {
  private boolean enabled = false;
  private String origin = "";
  /** ADR-0033 §2: a browser session ends after this long without an owner request (5 minutes to 8 hours). */
  private Duration idleTimeout = Duration.ofMinutes(30);
  /** ADR-0033 §2: and after this long in all, however active (1 hour to 7 days, at least the idle timeout). */
  private Duration lifetime = Duration.ofHours(12);
  /** ADR-0033 §2: reveals per browser session in any five minutes before the password is asked again (0 off, to 100). */
  private int revealBudget = 10;

  public boolean isEnabled() {
    return enabled;
  }

  public void setEnabled(boolean enabled) {
    this.enabled = enabled;
  }

  public String getOrigin() {
    return origin;
  }

  public void setOrigin(String origin) {
    this.origin = origin == null ? "" : origin;
  }

  public Duration getIdleTimeout() {
    return idleTimeout;
  }

  public void setIdleTimeout(Duration idleTimeout) {
    this.idleTimeout = idleTimeout;
  }

  public Duration getLifetime() {
    return lifetime;
  }

  public void setLifetime(Duration lifetime) {
    this.lifetime = lifetime;
  }

  public int getRevealBudget() {
    return revealBudget;
  }

  public void setRevealBudget(int revealBudget) {
    this.revealBudget = revealBudget;
  }
}
