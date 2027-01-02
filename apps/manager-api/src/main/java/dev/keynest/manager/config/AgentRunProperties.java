package dev.keynest.manager.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * ADR-0047 §9: an AI agent may ask for a run that the owner approves. Off by default. Until a person outside the project
 * has reviewed it, turning it on also takes the sentence in {@link #MADE_UP_LOGINS_ONLY}.
 */
@ConfigurationProperties(prefix = "keynest.agent-runs")
public class AgentRunProperties {
  /** The only value of {@code unreviewed} that lets Keynest start with agent runs on. */
  public static final String MADE_UP_LOGINS_ONLY = "made-up-logins-only";

  private boolean enabled;
  private String unreviewed = "";

  public boolean isEnabled() {
    return enabled;
  }

  public void setEnabled(boolean enabled) {
    this.enabled = enabled;
  }

  public String getUnreviewed() {
    return unreviewed;
  }

  public void setUnreviewed(String unreviewed) {
    this.unreviewed = unreviewed == null ? "" : unreviewed.trim();
  }
}
