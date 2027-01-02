package dev.keynest.manager.ai;

import dev.keynest.manager.config.AiOffer;
import dev.keynest.manager.config.AiProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.Comparator;
import java.util.List;

/** ADR-0040 §2: a provider is offered only when AI is on and the operator has set that provider up. */
@Component
public class AiCatalog implements AiOffer {
  /** The order Manager Web lists them in, before the operator's own servers in the order of their settings. With more than one it chooses none in advance (ADR-0042 §1). */
  private static final List<String> ORDER = List.of("openai", "anthropic", "gemini", "mistral", "groq", "openrouter",
    "kimi", "deepseek", "xai", "together", "fireworks", "cerebras", "zai");
  private static final Logger log = LoggerFactory.getLogger(AiCatalog.class);
  private final AiProperties properties;
  private final List<AiProvider> providers;

  public AiCatalog(AiProperties properties, List<AiProvider> providers) {
    this.properties = properties;
    this.providers = List.copyOf(providers);
    var known = providers.stream().map(AiProvider::id).toList();
    long unknown = properties.getProviders().stream().filter(name -> !known.contains(name)).count();
    if (properties.isEnabled() && unknown > 0)
      log.warn("KEYNEST_AI_PROVIDERS holds {} name(s) that Keynest has no provider for; they are ignored", unknown);
  }

  @Override
  public List<Provider> providers() {
    if (!properties.isEnabled())
      return List.of();
    return providers.stream().filter(AiProvider::configured)
      .sorted(Comparator.comparingInt(provider -> position(provider.id())))
      .map(provider -> new Provider(provider.id(), provider.name(), provider.model(), provider.tried(),
        provider.needsKey(), provider.checksKey(), provider.ownServer(), provider.notice()))
      .toList();
  }

  private static int position(String id) {
    int known = ORDER.indexOf(id);
    return known < 0 ? ORDER.size() : known;
  }

  @Override
  public boolean rulesSuggest() {
    return properties.rulesSuggestOffered() && !providers().isEmpty();
  }

  @Override
  public boolean rulesError() {
    return properties.rulesErrorOffered() && !providers().isEmpty();
  }

  @Override
  public boolean breachHelper() {
    return properties.breachHelperOffered() && !providers().isEmpty();
  }
}
