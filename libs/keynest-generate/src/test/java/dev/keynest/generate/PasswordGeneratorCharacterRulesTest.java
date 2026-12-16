package dev.keynest.generate;

import dev.keynest.policy.PasswordPolicy;
import dev.keynest.policy.PasswordValidator;
import dev.keynest.policy.charset.CharacterClass;
import dev.keynest.policy.charset.CharacterRules;
import dev.keynest.policy.charset.CharacterSet;
import dev.keynest.policy.rules.PasswordRulesParser;
import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Generation under version 2 character rules (ADR-0030 §1). */
class PasswordGeneratorCharacterRulesTest {

  private final PasswordGenerator generator = new PasswordGenerator();

  @Test
  void drawsOnlyFromTheAllowedCharactersAndMeetsEveryGroup() {
    CharacterSet allowed = CharacterSet.of(List.of(CharacterClass.LOWER, CharacterClass.DIGIT), "%&_?#=");
    CharacterSet symbols = CharacterSet.of(List.of(), "%&_?#=");
    PasswordPolicy policy = PasswordPolicy.builder().minLength(8).maxLength(20).requireUpper(false).requireSymbol(false)
      .minCategories(0).excludeAmbiguous(true).maxConsecutive(2)
      .characterRules(new CharacterRules(allowed, List.of(symbols, CharacterSet.of(CharacterClass.DIGIT)))).build();
    for (int i = 0; i < 500; i++) {
      String password = generator.generate(policy);
      assertTrue(PasswordValidator.validate(password, policy).valid(), password);
      assertTrue(password.chars().allMatch(c -> policy.effectiveAllowedCharacters().indexOf(c) >= 0), password);
      assertTrue(password.chars().anyMatch(symbols::contains), password);
    }
  }

  @Test
  void typeFlagsDrawFromTheAllowedCharactersOfThatType() {
    // The version 1 symbol alphabet holds none of these; the generator must use the site's own symbols.
    CharacterSet allowed = CharacterSet.of(List.of(CharacterClass.UPPER, CharacterClass.LOWER, CharacterClass.DIGIT),
      "~;");
    PasswordPolicy policy = PasswordPolicy.builder().minLength(10).maxLength(10).forbidUsernameSubstring(false)
      .bannedSubstrings(List.of()).characterRules(new CharacterRules(allowed, List.of())).build();
    for (int i = 0; i < 200; i++) {
      String password = generator.generate(policy);
      assertTrue(PasswordValidator.validate(password, policy).valid(), password);
      assertTrue(password.indexOf('~') >= 0 || password.indexOf(';') >= 0, password);
    }
  }

  @Test
  void everyReadableRuleGeneratesValidPasswords() {
    String[] rules = {
      "minlength: 8; maxlength: 20; max-consecutive: 3; required: lower, upper; required: digit, [!@#$%^&*()];",
      "maxlength: 6; max-consecutive: 3; allowed: digit;",
      "minlength: 8; required: lower; required: upper; required: digit; required: [-^!$%/()=?+#.,;:~*@{}_&[]];",
      "required: [ab]; required: [cd]; required: [ef]; required: [gh]; required: [ij]; required: [kl]; "
        + "required: [mn]; required: [pq]; maxlength: 8; max-consecutive: 1",};
    for (String rule : rules) {
      PasswordPolicy policy = PasswordRulesParser
        .parseToPolicy(rule, "keynest.site.example", PasswordPolicy.defaultPolicy()).policy();
      for (int i = 0; i < 100; i++) {
        String password = generator.generate(policy);
        assertTrue(PasswordValidator.validate(password, policy).valid(), rule + " -> " + password);
      }
    }
  }

  private static PasswordPolicy v2(String allowed, List<CharacterSet> groups, int min, int max, Integer run) {
    return PasswordPolicy.builder().minLength(min).maxLength(max).requireUpper(false).requireLower(false)
      .requireDigit(false).requireSymbol(false).minCategories(0).forbidUsernameSubstring(false)
      .bannedSubstrings(List.of()).bannedRegexes(List.of()).excludeAmbiguous(false).maxConsecutive(run)
      .characterRules(new CharacterRules(CharacterSet.of(List.of(), allowed), groups)).build();
  }

  @Test
  void meetsTightRunLimitsOverSmallAlphabets() {
    PasswordPolicy twoLetters = v2("ab", List.of(), 32, 32, 1);
    PasswordPolicy digits = v2("0123456789", List.of(), 200, 200, 1);
    for (int i = 0; i < 50; i++) {
      String alternating = generator.generate(twoLetters);
      assertTrue(PasswordValidator.validate(alternating, twoLetters).valid(), alternating);
      String numbers = generator.generate(digits);
      assertTrue(PasswordValidator.validate(numbers, digits).valid(), numbers);
    }
  }

  @Test
  void refusesLengthsThatOneAllowedCharacterCannotReach() {
    PasswordPolicy single = v2("a", List.of(), 1, 64, 2);
    assertEquals(2, single.longestReachableLength());
    assertEquals("a", generator.generate(single));
    assertEquals("aa", generator.generate(single, 2));
    assertThrows(IllegalArgumentException.class, () -> generator.generate(single, 5));
  }

  @Test
  void fitsRequiredCharactersIntoShortLengths() {
    // Overlapping groups: "abc", "cde" and "c" are all met by one 'c', so a single character is enough.
    PasswordPolicy overlapping = v2("abcdef",
      List.of(CharacterSet.of(List.of(), "abc"), CharacterSet.of(List.of(), "cde"), CharacterSet.of(List.of(), "c")), 1,
      1, null);
    assertEquals(1, overlapping.requirementPlan().minimumCharacters());
    for (int i = 0; i < 50; i++) {
      assertEquals("c", generator.generate(overlapping));
    }
    // The default length rises to fit three disjoint groups even though the minimum is 1.
    PasswordPolicy three = v2("Aa1", List.of(CharacterSet.of(CharacterClass.UPPER),
      CharacterSet.of(CharacterClass.LOWER), CharacterSet.of(CharacterClass.DIGIT)), 1, 64, null);
    assertEquals(3, three.shortestGeneratedLength());
    for (int i = 0; i < 50; i++) {
      String password = generator.generate(three);
      assertTrue(PasswordValidator.validate(password, three).valid(), password);
    }
    assertThrows(IllegalArgumentException.class, () -> generator.generate(three, 2));
  }

  @Test
  void refusesPoliciesWhoseRequiredCharactersCannotFit() {
    List<CharacterSet> five = List.of(CharacterSet.of(List.of(), "a"), CharacterSet.of(List.of(), "b"),
      CharacterSet.of(List.of(), "c"), CharacterSet.of(List.of(), "d"), CharacterSet.of(List.of(), "e"));
    assertThrows(IllegalArgumentException.class, () -> v2("abcde", five, 1, 3, null));
    assertEquals(5, v2("abcde", five, 1, 5, null).requirementPlan().minimumCharacters());
  }

  @Test
  void minCategoriesCountsTowardTheShortestLength() {
    PasswordPolicy policy = PasswordPolicy.builder().minLength(1).maxLength(8).requireUpper(false).requireLower(false)
      .requireDigit(false).requireSymbol(false).minCategories(3).forbidUsernameSubstring(false)
      .bannedSubstrings(List.of()).bannedRegexes(List.of())
      .characterRules(new CharacterRules(CharacterSet.asciiPrintable(), List.of())).build();
    assertEquals(3, policy.shortestGeneratedLength());
    for (int i = 0; i < 50; i++) {
      String password = generator.generate(policy);
      assertTrue(PasswordValidator.validate(password, policy).valid(), password);
    }
  }

  @Test
  void generatesAtAChosenLength() {
    PasswordPolicy policy = PasswordPolicy.defaultPolicy();
    assertEquals(40, generator.generate(policy, 40).length());
    assertEquals(policy.minLength(), generator.generate(policy).length());
    assertThrows(IllegalArgumentException.class, () -> generator.generate(policy, policy.minLength() - 1));
    assertThrows(IllegalArgumentException.class, () -> generator.generate(policy, policy.maxLength() + 1));
  }

  @Test
  void versionOnePoliciesGenerateAsBefore() {
    // The version 1 path still uses the version 1 alphabets and stays repeatable for a fixed random source.
    PasswordPolicy policy = PasswordPolicy.defaultPolicy();
    String first = new PasswordGenerator(new FixedRandom(), 10).generate(policy);
    String second = new PasswordGenerator(new FixedRandom(), 10).generate(policy);
    assertEquals(first, second);
    assertTrue(first.chars().allMatch(c -> PasswordValidator.charsetFor(policy).indexOf(c) >= 0));
  }

  /** Deterministic random for repeatability checks. */
  private static final class FixedRandom extends SecureRandom {
    private static final long serialVersionUID = 1L;
    private final java.util.Random random = new java.util.Random(42);

    @Override
    public int nextInt(int bound) {
      return random.nextInt(bound);
    }
  }
}
