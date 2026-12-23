package dev.keynest.manager.config;

import java.util.List;

/**
 * What Manager Web is told about the AI features (ADR-0039 §2, ADR-0040 §2), without the account settings depending on
 * the AI adapters.
 */
public interface AiOffer {
  /** A provider the operator has set up, with the name Manager Web shows. */
  record Provider(String id, String name) {
  }

  /** The providers offered, in a fixed order; empty when AI is off or no provider is set up. */
  List<Provider> providers();

  /** Whether rules suggested from pasted text are offered: both switches on and at least one provider set up. */
  boolean rulesSuggest();
}
