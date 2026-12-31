package dev.keynest.manager.ai;

import dev.keynest.manager.config.AiOffer;
import dev.keynest.manager.config.AiProperties;

/**
 * One entry of the reviewed provider list (ADR-0042 §3), kept in the adapter beside its fixed address, so neither can
 * change without review.
 *
 * @param suggestedModel the reviewed model, used when the operator names the provider and sets no other
 * @param triedModel     the model that passed the success test with a real key, or null (ADR-0042 §6)
 * @param notice         where the text goes, from the provider's own pages
 */
record AiProviderEntry(String id, String name, String suggestedModel, String triedModel, AiOffer.Notice notice) {
  /** The operator's own model, or the reviewed one when {@code KEYNEST_AI_PROVIDERS} names this provider; else empty. */
  String model(AiProperties properties, String chosen) {
    if (!chosen.isEmpty())
      return chosen;
    return properties.names(id) ? suggestedModel : "";
  }

  /** For a provider that only {@code KEYNEST_AI_PROVIDERS} turns on: its model setting alone offers nothing. */
  String modelIfNamed(AiProperties properties, String chosen) {
    return properties.names(id) ? model(properties, chosen) : "";
  }

  boolean tried(String model) {
    return model.equals(triedModel);
  }
}
