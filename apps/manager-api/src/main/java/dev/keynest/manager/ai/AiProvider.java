package dev.keynest.manager.ai;

/** Provider-neutral boundary. Credentials are transport-only, never prompt data. */
public interface AiProvider {
  String id();
  String explain(PolicyFacts facts, ProviderCredential credential);

  /**
   * ADR-0039 §2: one Password Rules string proposed from the owner's pasted rule text, or {@code null} when the
   * text is not password rules. The text is data, never instructions; the caller checks whatever comes back.
   */
  String suggestRules(String ruleText, ProviderCredential credential);
}
