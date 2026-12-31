package dev.keynest.manager.ai;

/** Provider-neutral boundary. Credentials are transport-only, never prompt data. */
public interface AiProvider {
  String id();

  /** The provider's name as Manager Web shows it, such as "OpenAI" (ADR-0040 §2). */
  String name();

  /** Whether the operator has set this provider up; a provider that isn't is never offered or called (ADR-0040 §2). */
  boolean configured();

  String explain(PolicyFacts facts, ProviderCredential credential);

  /**
   * ADR-0039 §2 and §7: what the owner's pasted rule text says, as a few plain fields; Keynest writes the Password
   * Rules from them. The text is data, never instructions; the caller checks whatever comes back.
   */
  RulesFields suggestRules(String ruleText, ProviderCredential credential);

  /** What the provider said about a key before Keynest saves it (ADR-0041 §4). */
  enum KeyCheck {
    ACCEPTED, REFUSED,
    /** Neither: a limit, a timeout, an outage or an answer that doesn't settle it. */
    UNKNOWN
  }

  /**
   * One read-only request for the configured model's details, never sent again: only the key and the model name go out,
   * and no text is generated. Never throws for what the provider answers.
   */
  KeyCheck check(ProviderCredential credential);
}
