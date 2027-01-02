package dev.keynest.manager.ai;

import com.fasterxml.jackson.annotation.JsonInclude;
import dev.keynest.manager.config.AiProperties;
import dev.keynest.manager.policy.CheckedRules;
import dev.keynest.manager.policy.StatedRules;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;

/**
 * ADR-0046 §4: reads a website's pasted error, to fill in the form that corrects an item's rules. Only the pasted text
 * goes to the provider: this service takes no rules, item or password, so it can't send them. What comes back are fixed
 * fields, kept only when the rules that Keynest writes from them pass its own parser. Nothing is stored, and nothing
 * applies before the owner chooses to use the corrected rules, which is another request without AI.
 */
@Service
public class AiRulesErrorService {
  private final AiProperties properties;
  private final Map<String, AiProvider> providers;
  private final AiProviderCalls calls;

  public AiRulesErrorService(AiProperties properties, List<AiProvider> providers, AiProviderCalls calls) {
    this.properties = properties;
    this.providers = providers.stream().collect(Collectors.toUnmodifiableMap(AiProvider::id, Function.identity()));
    this.calls = calls;
  }

  public void requireEnabled() {
    if (!properties.rulesErrorOffered())
      throw new AiFailure(AiFailure.Code.AI_DISABLED);
  }

  public Reading read(UUID owner, String providerId, String error, AiKeySource key) {
    requireEnabled();
    AiProvider provider = providers.get(providerId);
    if (provider == null || !provider.configured())
      throw new AiFailure(AiFailure.Code.AI_PROVIDER_UNSUPPORTED);
    if (!PastedError.acceptable(error))
      throw new AiFailure(AiFailure.Code.AI_INVALID_REQUEST);
    StatedRules fields = calls.call(owner, provider, key, credential -> provider.readRulesError(error, credential));
    if (fields == null || !fields.found())
      return Reading.nothing("NO_RULES");
    StatedRules tidied = fields.tidied();
    if (tidied.saysNothing())
      return Reading.nothing("NO_RULES");
    String written = tidied.toRules();
    String rules = written == null ? null : CheckedRules.canonical(written);
    return rules == null ? Reading.nothing("UNREADABLE") : new Reading(true, null, Stated.of(tidied), rules);
  }

  /**
   * What the error says, for the owner to check.
   *
   * @param found  whether it names a rule that Keynest can set
   * @param reason why not: {@code NO_RULES}, or {@code UNREADABLE} when the fields contradict each other
   * @param stated the fields, to fill in the form
   * @param rules  the same as Password Rules, by themselves and without the item's or the account's
   */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public record Reading(boolean found, String reason, Stated stated, String rules) {
    static Reading nothing(String reason) {
      return new Reading(false, reason, null, null);
    }

    /** The fixed result the security event carries. */
    String result() {
      return found ? "FOUND" : reason;
    }

    /** Debug logging prints nothing from the error (T11). */
    @Override
    public String toString() {
      return "Reading[found=" + found + (reason == null ? "" : ", reason=" + reason) + "]";
    }
  }

  /** The fields under the names that {@code POST /vault/item-rules/correct} takes them in. */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public record Stated(Integer minLength, Integer maxLength, StatedRules.Use uppercase, StatedRules.Use lowercase,
    StatedRules.Use digit, StatedRules.Use symbol, boolean letterRequired, boolean digitOrSymbolRequired,
    StatedRules.Symbols symbolsAllowed, String symbolsList, String requiredSymbolsList, StatedRules.Spaces spaces,
    Integer maxConsecutive) {
    static Stated of(StatedRules fields) {
      return new Stated(fields.minLength(), fields.maxLength(), fields.upper(), fields.lower(), fields.digit(),
        fields.symbol(), fields.letterRequired(), fields.digitOrSymbolRequired(), fields.symbolsAllowed(),
        fields.symbolsList(), fields.requiredSymbolsList(), fields.spaces(), fields.maxConsecutive());
    }

    @Override
    public String toString() {
      return "Stated[redacted]";
    }
  }
}
