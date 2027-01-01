package dev.keynest.manager.policy;

import dev.keynest.policy.PasswordPolicy;
import dev.keynest.policy.rules.PasswordRules;
import dev.keynest.policy.rules.PasswordRulesParser;
import dev.keynest.policy.rules.PasswordRulesWriter;
import dev.keynest.policy.schema.PasswordPolicyLoader;
import dev.keynest.policy.schema.PolicyDocumentWriter;
import dev.keynest.policy.PolicyOperation;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * The two-parser rule of ADR-0039 §2 for rules that Keynest wrote from someone else's words: a string is kept only when
 * the Password Rules parser reads it cleanly and the policy it gives loads through the policy schema.
 */
public final class CheckedRules {
  private CheckedRules() {
  }

  /**
   * The Password Rules half: parsed with no notes, written back, and read again to exactly the same rules. Answers the
   * writer's canonical string, or {@code null}.
   */
  public static String canonical(String proposed) {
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

  /**
   * The Keynest half for the rules that decide what characters and lengths a password may have. What else the account
   * adds, such as blocked strings and its expiry window, was checked when the account saved it.
   */
  public static boolean policyAccepted(PasswordPolicy policy) {
    try {
      PasswordPolicy checked = PasswordPolicy.builder().id("keynest.checked").minLength(policy.minLength())
        .maxLength(policy.maxLength()).requireUpper(policy.requireUpper()).requireLower(policy.requireLower())
        .requireDigit(policy.requireDigit()).requireSymbol(policy.requireSymbol()).minCategories(policy.minCategories())
        .excludeAmbiguous(policy.excludeAmbiguous()).forbidWhitespace(policy.forbidWhitespace())
        .characterRules(policy.characterRules()).maxConsecutive(policy.maxConsecutive()).build();
      return policyFileAccepted(
        PolicyDocumentWriter.write(checked, "Keynest check", List.of(PolicyOperation.values())).toString());
    } catch (IllegalArgumentException noDocumentForm) {
      return false;
    }
  }

  /** The Keynest half: the converted rules as a policy file must load through the policy schema. */
  public static boolean policyFileAccepted(String policyFile) {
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
}
