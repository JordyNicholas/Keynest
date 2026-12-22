package dev.keynest.manager.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "keynest.ai")
public class AiProperties {
  private boolean enabled;
  private String openaiModel = "";
  /** ADR-0039 §2: rules suggested from pasted text; also needs {@link #isEnabled()}. */
  private boolean rulesSuggestEnabled;
  public boolean isEnabled() {
    return enabled;
  }
  public void setEnabled(boolean enabled) {
    this.enabled = enabled;
  }
  /** Whether rules suggested from pasted text are offered: both switches are on (ADR-0039 §2). */
  public boolean rulesSuggestOffered() {
    return enabled && rulesSuggestEnabled;
  }

  public boolean isRulesSuggestEnabled() {
    return rulesSuggestEnabled;
  }
  public void setRulesSuggestEnabled(boolean rulesSuggestEnabled) {
    this.rulesSuggestEnabled = rulesSuggestEnabled;
  }
  public String getOpenaiModel() {
    return openaiModel;
  }
  public void setOpenaiModel(String model) {
    this.openaiModel = model == null ? "" : model;
  }
}
