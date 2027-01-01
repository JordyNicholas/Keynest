package dev.keynest.manager.config;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "keynest.ai")
public class AiProperties {
  private boolean enabled;
  /** ADR-0042 §3: the reviewed providers the operator names; the ones with a model set below are on without it. */
  private List<String> providers = List.of();
  private String openaiModel = "";
  /** ADR-0040: no default; Gemini is offered only once the operator sets a reviewed model. */
  private String geminiModel = "";
  /** ADR-0042 §3: replaces Anthropic's reviewed model; it doesn't turn Anthropic on by itself. */
  private String anthropicModel = "";
  /** ADR-0042 §3: by provider ID, the model that replaces a reviewed one; it doesn't turn a provider on by itself. */
  private Map<String, String> models = Map.of();
  /** ADR-0039 §2: rules suggested from pasted text; also needs {@link #isEnabled()}. */
  private boolean rulesSuggestEnabled;
  /** ADR-0045 §6: pasted breach notices read with AI; also needs {@link #isEnabled()}. */
  private boolean breachHelperEnabled;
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
  /** Whether a pasted breach notice can be read with AI: both switches are on (ADR-0045 §6). */
  public boolean breachHelperOffered() {
    return enabled && breachHelperEnabled;
  }

  public boolean isBreachHelperEnabled() {
    return breachHelperEnabled;
  }
  public void setBreachHelperEnabled(boolean breachHelperEnabled) {
    this.breachHelperEnabled = breachHelperEnabled;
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
  public List<String> getProviders() {
    return List.copyOf(providers);
  }
  public void setProviders(List<String> providers) {
    List<String> named = providers == null ? List.of() : providers;
    this.providers = named.stream().map(name -> name.strip().toLowerCase(Locale.ROOT)).filter(name -> !name.isEmpty())
      .distinct().toList();
  }
  /** Whether the operator named this provider in {@code KEYNEST_AI_PROVIDERS}. */
  public boolean names(String providerId) {
    return providers.contains(providerId);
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
  public String getAnthropicModel() {
    return anthropicModel;
  }
  public void setAnthropicModel(String model) {
    this.anthropicModel = model == null ? "" : model;
  }
  public Map<String, String> getModels() {
    return Map.copyOf(models);
  }
  public void setModels(Map<String, String> models) {
    this.models = models == null ? Map.of() : Map.copyOf(models);
  }
  /** The operator's own model for a provider, or empty. */
  public String modelFor(String providerId) {
    return models.getOrDefault(providerId, "");
  }
}
