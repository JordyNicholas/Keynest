package dev.keynest.manager.ai;

import dev.keynest.manager.config.AiProperties;
import dev.keynest.manager.policy.AccountPasswordPolicyService;
import dev.keynest.policy.rules.PasswordRules;
import dev.keynest.policy.rules.PasswordRulesParser;
import dev.keynest.policy.rules.PasswordRulesWriter;
import dev.keynest.policy.schema.PasswordPolicyLoader;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;

/**
 * ADR-0039 §2 and §7: Password Rules suggested from the owner's pasted rule text. Only the text goes to the provider;
 * only a few fixed fields come back ({@link RulesFields}), and Keynest writes the rules from them. They are kept only if
 * both parsers accept them: the Password Rules parser with no notes and an exact writer round trip, and the Keynest
 * policy schema. The answer carries Keynest's own canonical string and
 * conversion, never the model's text. Nothing is stored.
 */
@Service
public class AiRulesSuggestionService {
  /** The most characters of pasted text sent, the same cap as the rules parser. */
  public static final int MAX_TEXT_LENGTH = PasswordRulesParser.MAX_INPUT_LENGTH;
  /** The provider adapter's data block delimiter; text holding it is refused rather than escaped. */
  static final String DELIMITER = "KEYNEST_DATA";

  private final AiProperties properties;
  private final Map<String, AiProvider> providers;
  private final AiAdmission admission;
  private final AccountPasswordPolicyService policies;

  public AiRulesSuggestionService(AiProperties properties, List<AiProvider> providers, AiAdmission admission,
    AccountPasswordPolicyService policies) {
    this.properties = properties;
    this.providers = providers.stream().collect(Collectors.toUnmodifiableMap(AiProvider::id, Function.identity()));
    this.admission = admission;
    this.policies = policies;
  }

  /** Whether Manager Web should offer the suggestion: both switches on. */
  public boolean enabled() {
    return properties.rulesSuggestOffered();
  }

  public void requireEnabled() {
    if (!enabled())
      throw new AiFailure(AiFailure.Code.AI_DISABLED);
  }

  public Suggestion suggest(UUID owner, String providerId, String text, String suppliedKey) {
    requireEnabled();
    AiProvider provider = providers.get(providerId);
    if (provider == null || !provider.configured())
      throw new AiFailure(AiFailure.Code.AI_PROVIDER_UNSUPPORTED);
    if (!acceptable(text))
      throw new AiFailure(AiFailure.Code.AI_INVALID_REQUEST);
    RulesFields fields;
    try (var credential = new ProviderCredential(suppliedKey); var lease = admission.acquire(owner)) {
      fields = provider.suggestRules(text, credential);
    } catch (AiFailure failure) {
      throw failure;
    } catch (RuntimeException ignored) {
      throw new AiFailure(AiFailure.Code.AI_UNAVAILABLE);
    }
    if (fields == null || !fields.found() || fields.saysNothing())
      return Suggestion.NO_RULES;
    String proposed = fields.toRules();
    if (proposed == null)
      return Suggestion.UNREADABLE;
    String canonical = checked(proposed);
    if (canonical == null)
      return Suggestion.UNREADABLE;
    AccountPasswordPolicyService.Converted converted;
    try {
      converted = policies.convert(owner, new AccountPasswordPolicyService.ConvertRequest(null, canonical));
    } catch (RuntimeException unreadable) {
      return Suggestion.NOT_USABLE;
    }
    if (!converted.notes().isEmpty() || !schemaAccepts(converted.policyFile()))
      return Suggestion.NOT_USABLE;
    return new Suggestion(true, canonical, converted, null);
  }

  /** Plain text the owner pasted: not blank, within the cap, no control characters but line breaks and tabs. */
  static boolean acceptable(String text) {
    if (text == null || text.isBlank() || text.length() > MAX_TEXT_LENGTH || text.contains(DELIMITER))
      return false;
    return text.codePoints()
      .noneMatch(c -> (Character.isISOControl(c) && c != '\n' && c != '\r' && c != '\t') || c == 0x2028 || c == 0x2029);
  }

  /**
   * The Password Rules half of the two-parser rule: parsed with no notes, written back, and read again to exactly the
   * same rules. Answers the writer's canonical string, or {@code null}.
   */
  static String checked(String proposed) {
    try {
      PasswordRulesParser.Parsed parsed = PasswordRulesParser.parse(proposed);
      if (!parsed.notes().isEmpty())
        return null;
      String canonical = PasswordRulesWriter.write(parsed.rules());
      PasswordRulesParser.Parsed again = PasswordRulesParser.parse(canonical);
      PasswordRules rules = parsed.rules();
      return again.notes().isEmpty() && rules.equals(again.rules()) ? canonical : null;
    } catch (RuntimeException unreadable) {
      return null;
    }
  }

  /** The Keynest half: the converted rules as a policy file must load through the policy schema. */
  private static boolean schemaAccepts(String policyFile) {
    if (policyFile == null)
      return false;
    try {
      PasswordPolicyLoader.load(new ByteArrayInputStream(policyFile.getBytes(StandardCharsets.UTF_8)))
        .toRuntimePolicy();
      return true;
    } catch (RuntimeException invalid) {
      return false;
    }
  }

  /**
   * The answer. {@code found} is false when the text gave no rules both parsers accept; then only {@code reason} is
   * set. {@code rules} is Keynest's canonical string; {@code converted} what those rules mean with the account's rules.
   * {@code reason} says why nothing was found, as a fixed value, never the provider's text: {@code NO_RULES} when the
   * provider found no password rules, {@code UNREADABLE} when its fields contradict each other or give rules
   * Keynest's parser doesn't read cleanly, and {@code NOT_USABLE} when Keynest reads the rules but can't use them as an item's rules.
   */
  public record Suggestion(boolean found, String rules, AccountPasswordPolicyService.Converted converted,
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) String reason) {
    static final Suggestion NO_RULES = new Suggestion(false, null, null, "NO_RULES");
    static final Suggestion UNREADABLE = new Suggestion(false, null, null, "UNREADABLE");
    static final Suggestion NOT_USABLE = new Suggestion(false, null, null, "NOT_USABLE");

    /** The fixed result the security event carries (ADR-0009, ADR-0039): FOUND or the reason. */
    String result() {
      return found ? "FOUND" : reason;
    }

    /** Debug logging of the answer prints no rules: they come from the owner's pasted text (T11). */
    @Override
    public String toString() {
      return "Suggestion[found=" + found + (reason == null ? "" : ", reason=" + reason) + "]";
    }
  }
}
