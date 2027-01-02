package dev.keynest.manager.ai;

import dev.keynest.manager.config.AiOffer;
import dev.keynest.manager.policy.StatedRules;

/** Provider-neutral boundary. Credentials are transport-only, never prompt data. */
public interface AiProvider {
  String id();

  /** The provider's name as Manager Web shows it, such as "OpenAI" (ADR-0040 §2). */
  String name();

  /** Whether the operator has set this provider up; a provider that isn't is never offered or called (ADR-0040 §2). */
  boolean configured();

  /** The model in use, which Manager Web names when nobody has tried it with a real key (ADR-0042 §6). */
  default String model() {
    return "";
  }

  /** Whether this provider and model passed the success test with a real key (ADR-0042 §6). */
  default boolean tried() {
    return false;
  }

  /** What the provider does with the text (ADR-0042 §5). Every real adapter has one; without it the page says so. */
  default AiOffer.Notice notice() {
    return null;
  }

  /** Whether each user brings a key; false only for the operator's own servers set to need none (ADR-0042 §4). */
  default boolean needsKey() {
    return true;
  }

  /** Whether {@link #check} asks anything; false where no address is known that only reads and needs the key. */
  default boolean checksKey() {
    return true;
  }

  /** {@code private} or {@code public} for a server the operator added, or null for a reviewed provider. */
  default String ownServer() {
    return null;
  }

  String explain(PolicyFacts facts, ProviderCredential credential);

  /**
   * ADR-0039 §2 and §7: what the owner's pasted rule text says, as a few plain fields; Keynest writes the Password
   * Rules from them. The text is data, never instructions; the caller checks whatever comes back.
   */
  StatedRules suggestRules(String ruleText, ProviderCredential credential);

  /**
   * ADR-0046 §4: what a website's pasted error says, as the same fields, with an instruction of its own. The text is
   * data, never instructions; the caller checks whatever comes back.
   */
  StatedRules readRulesError(String error, ProviderCredential credential);

  /**
   * ADR-0045 §4: what a cleaned breach notice says, as a few plain fields. The text is data, never instructions; the
   * caller checks whatever comes back against the text.
   */
  BreachFields readBreachNotice(String cleaned, ProviderCredential credential);

  /** What the provider said about a key before Keynest saves it (ADR-0041 §4). */
  enum KeyCheck {
    ACCEPTED, REFUSED,
    /** Neither: a limit, a timeout, an outage or an answer that doesn't settle it. */
    UNKNOWN
  }

  /**
   * One read-only request for the configured model's details, never sent again: only the key and the model name go out,
   * and no text is generated. Without {@link #checksKey} it sends nothing and answers {@code UNKNOWN}. Never throws for what the provider answers.
   */
  KeyCheck check(ProviderCredential credential);
}
