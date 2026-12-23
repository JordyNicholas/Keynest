package dev.keynest.manager.ai;

import dev.keynest.manager.config.AiOffer;
import dev.keynest.manager.config.AiProperties;
import org.springframework.stereotype.Component;

import java.util.Comparator;
import java.util.List;

/** ADR-0040 §2: a provider is offered only when AI is on and the operator has set that provider up. */
@Component
public class AiCatalog implements AiOffer {
  private final AiProperties properties;
  private final List<AiProvider> providers;

  public AiCatalog(AiProperties properties, List<AiProvider> providers) {
    this.properties = properties;
    this.providers = List.copyOf(providers);
  }

  @Override
  public List<Provider> providers() {
    if (!properties.isEnabled())
      return List.of();
    return providers.stream().filter(AiProvider::configured)
      .map(provider -> new Provider(provider.id(), provider.name())).sorted(Comparator.comparing(Provider::id))
      .toList();
  }

  @Override
  public boolean rulesSuggest() {
    return properties.rulesSuggestOffered() && !providers().isEmpty();
  }
}
