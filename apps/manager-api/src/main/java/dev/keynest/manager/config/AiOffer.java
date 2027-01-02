package dev.keynest.manager.config;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;

/**
 * What Manager Web is told about the AI features (ADR-0039 §2, ADR-0040 §2), without the account settings depending on
 * the AI adapters.
 */
public interface AiOffer {
  /**
   * A provider the operator has set up, with what Manager Web shows before anything is sent (ADR-0042 §5 and §6).
   *
   * @param tried     whether this provider and model passed the success test with a real key
   * @param needsKey  whether each user brings a key
   * @param checksKey whether Keynest asks the provider about a key before saving it (ADR-0041 §4)
   * @param ownServer {@code private} or {@code public} for a server the operator added, which has no notice of its own;
   *                  absent for a reviewed provider. Its address is never told, because it can name internal machines
   */
  record Provider(String id, String name, String model, boolean tried, boolean needsKey, boolean checksKey,
    @JsonInclude(JsonInclude.Include.NON_NULL) String ownServer,
    @JsonInclude(JsonInclude.Include.NON_NULL) Notice notice) {
  }

  /**
   * What a provider does with the text, in Keynest's words from the provider's own pages.
   *
   * @param checkedOn the day Keynest read those pages, as {@code 2026-12-31}
   */
  record Notice(String company, String training, String keeps, String place, String terms, String checkedOn) {
  }

  /** The providers offered, in a fixed order; empty when AI is off or no provider is set up. */
  List<Provider> providers();

  /** Whether rules suggested from pasted text are offered: both switches on and at least one provider set up. */
  boolean rulesSuggest();

  /** Whether a website's pasted error can be read with AI: both switches on and at least one provider set up. */
  boolean rulesError();

  /** Whether a pasted breach notice can be read with AI: both switches on and at least one provider set up. */
  boolean breachHelper();
}
