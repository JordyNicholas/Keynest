package dev.keynest.manager.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** ADR-0043 §5: run tokens, off until the operator turns them on. Making one also needs browser sessions. */
@ConfigurationProperties(prefix = "keynest.run-tokens")
public class RunTokenProperties {
  private boolean enabled;

  /** Whether tokens can be made and used; listing and revoking always work. */
  public boolean isEnabled() {
    return enabled;
  }
  public void setEnabled(boolean enabled) {
    this.enabled = enabled;
  }
}
