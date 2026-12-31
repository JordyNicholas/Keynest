package dev.keynest.manager.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "keynest.ai")
public class AiProperties {
  private boolean enabled;
  private String openaiModel = "";
  /** ADR-0040: no default; Gemini is offered only once the operator sets a reviewed model. */
  private String geminiModel = "";
  /** ADR-0039 §2: rules suggested from pasted text; also needs {@link #isEnabled()}. */
  private boolean rulesSuggestEnabled;
  /** ADR-0041 §6: owners may save their own provider key; also needs {@link #isEnabled()} and browser sessions. */
  private boolean savedKeysEnabled;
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
  /** Whether owners may save and use a saved provider key: both switches are on (ADR-0041 §6). */
  public boolean savedKeysOffered() {
    return enabled && savedKeysEnabled;
  }

  public boolean isSavedKeysEnabled() {
    return savedKeysEnabled;
  }
  public void setSavedKeysEnabled(boolean savedKeysEnabled) {
    this.savedKeysEnabled = savedKeysEnabled;
  }
  public String getOpenaiModel() {
    return openaiModel;
  }
  public void setOpenaiModel(String model) {
    this.openaiModel = model == null ? "" : model;
  }
  public String getGeminiModel() {
    return geminiModel;
  }
  public void setGeminiModel(String model) {
    this.geminiModel = model == null ? "" : model;
  }
}
