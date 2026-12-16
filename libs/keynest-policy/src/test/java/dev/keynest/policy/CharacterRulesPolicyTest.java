package dev.keynest.policy;

import dev.keynest.policy.charset.CharacterClass;
import dev.keynest.policy.charset.CharacterRules;
import dev.keynest.policy.charset.CharacterSet;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Version 2 character rules and maxConsecutive in the policy, validator and explainer (ADR-0030 §1). */
class CharacterRulesPolicyTest {

  private static PasswordPolicy.Builder plain() {
    return PasswordPolicy.builder().minLength(8).maxLength(20).requireUpper(false).requireLower(false)
      .requireDigit(false).requireSymbol(false).minCategories(0).excludeAmbiguous(false).forbidWhitespace(false)
      .forbidUsernameSubstring(false).maxAgeDays(null);
  }

  private static CharacterRules rules(CharacterSet allowed, CharacterSet... required) {
    return new CharacterRules(allowed, List.of(required));
  }

  @Test
  void versionOnePoliciesHaveNoCharacterRules() {
    PasswordPolicy policy = PasswordPolicy.defaultPolicy();
    assertNull(policy.characterRules());
    assertNull(policy.maxConsecutive());
    assertNull(policy.effectiveAllowedCharacters());
  }

  @Test
  void validatorReportsCharactersOutsideTheAllowedSet() {
    PasswordPolicy policy = plain()
      .characterRules(rules(CharacterSet.of(List.of(CharacterClass.LOWER, CharacterClass.DIGIT), "%&_?#="))).build();
    assertTrue(PasswordValidator.validate("abc_123=xyz", policy).valid());
    assertEquals(List.of("password.char_not_allowed"), PasswordValidator.validate("abc!1234xyz", policy).violations());
    assertEquals(List.of("password.char_not_allowed"), PasswordValidator.validate("abcé1234xyz", policy).violations());
  }

  @Test
  void validatorReportsAMissingRequiredGroup() {
    CharacterSet digitOrBang = CharacterSet.of(List.of(CharacterClass.DIGIT), "!");
    PasswordPolicy policy = plain()
      .characterRules(rules(CharacterSet.asciiPrintable(), CharacterSet.of(CharacterClass.UPPER), digitOrBang)).build();
    assertTrue(PasswordValidator.validate("Abcdefg!", policy).valid());
    assertTrue(PasswordValidator.validate("Abcdefg7", policy).valid());
    assertEquals(List.of("password.require_set"), PasswordValidator.validate("abcdefg7", policy).violations());
    assertEquals(List.of("password.require_set"), PasswordValidator.validate("Abcdefgh", policy).violations());
  }

  @Test
  void validatorLimitsRunsOfOneCharacter() {
    PasswordPolicy policy = plain().maxConsecutive(3).build();
    assertTrue(PasswordValidator.validate("aaabbbccc", policy).valid());
    assertEquals(List.of("password.max_consecutive"), PasswordValidator.validate("abbbbcde", policy).violations());
    assertTrue(PasswordValidator.validate("abababab", plain().maxConsecutive(1).build()).valid());
    assertEquals(4, PasswordValidator.longestRun("xaaaay"));
    assertEquals(1, PasswordValidator.longestRun("x"));
  }

  @Test
  void effectiveAllowedCharactersDropAmbiguousCharactersAndSpaceWhenTheFlagsSaySo() {
    PasswordPolicy policy = plain().excludeAmbiguous(true).forbidWhitespace(true)
      .characterRules(rules(CharacterSet.asciiPrintable())).build();
    String allowed = policy.effectiveAllowedCharacters();
    assertEquals(95 - 5 - 1, allowed.length());
    assertTrue(allowed.chars().noneMatch(c -> "0OIl1 ".indexOf(c) >= 0));
    assertEquals(allowed, PasswordValidator.charsetFor(policy));
  }

  @Test
  void buildRefusesRulesNoPasswordCanMeet() {
    CharacterSet digits = CharacterSet.of(CharacterClass.DIGIT);
    // A required group the allowed set excludes.
    assertThrows(IllegalArgumentException.class,
      () -> plain().characterRules(rules(digits, CharacterSet.of(CharacterClass.UPPER))).build().toString());
    // Ambiguous exclusion leaves nothing of a group.
    assertThrows(IllegalArgumentException.class, () -> plain().excludeAmbiguous(true)
      .characterRules(rules(CharacterSet.asciiPrintable(), CharacterSet.of(List.of(), "0O"))).build());
    // A type flag the allowed set cannot meet.
    assertThrows(IllegalArgumentException.class,
      () -> plain().requireSymbol(true).characterRules(rules(digits)).build());
    assertThrows(IllegalArgumentException.class, () -> plain().minCategories(2).characterRules(rules(digits)).build());
    // One allowed character with a run limit below the length.
    assertThrows(IllegalArgumentException.class,
      () -> plain().maxConsecutive(2).characterRules(rules(CharacterSet.of(List.of(), "7"))).build());
  }

  @Test
  void maxConsecutiveStaysWithinItsBounds() {
    assertThrows(IllegalArgumentException.class, () -> plain().maxConsecutive(0).build());
    assertThrows(IllegalArgumentException.class, () -> plain().maxConsecutive(17).build());
    assertEquals(16, plain().maxConsecutive(16).build().maxConsecutive());
  }

  @Test
  void explainerDescribesTheNewRules() {
    PasswordPolicy policy = plain().maxConsecutive(3)
      .characterRules(
        rules(CharacterSet.of(List.of(CharacterClass.LOWER, CharacterClass.UPPER, CharacterClass.DIGIT), "-_."),
          CharacterSet.of(CharacterClass.DIGIT)))
      .build();
    String text = PolicyExplainer.explain(policy).asText();
    assertTrue(
      text.contains("May use only these characters: uppercase letters, lowercase letters, digits, or any of" + " -._."),
      text);
    assertTrue(text.contains("Must include at least one of: digits."), text);
    assertTrue(text.contains("more than 3 times in a row"), text);
  }
}
