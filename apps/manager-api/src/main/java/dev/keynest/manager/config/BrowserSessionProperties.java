package dev.keynest.manager.config;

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
}
