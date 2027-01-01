package dev.keynest.manager.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** ADR-0044 §8: read-only tools for AI agents that an owner connected. Off by default. */
@ConfigurationProperties(prefix = "keynest.agent-tools")
public class AgentToolsProperties {
  private boolean enabled;

  public boolean isEnabled() {
    return enabled;
  }

  public void setEnabled(boolean enabled) {
    this.enabled = enabled;
  }
}
