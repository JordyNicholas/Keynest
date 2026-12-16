package dev.keynest.policy.rules;

import dev.keynest.policy.PasswordPolicy;
import dev.keynest.policy.PasswordValidator;
import dev.keynest.policy.charset.CharacterClass;
import dev.keynest.policy.charset.CharacterRules;
import dev.keynest.policy.charset.CharacterSet;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Random;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Reading Password Rules strings (ADR-0030 §2).
 *
 * <p>The rule strings in {@link #REAL_RULES} are copied from apple/password-manager-resources
 * ({@code quirks/password-rules.json}), Copyright 2020 - 2026 Apple Inc., MIT License.
 */
class PasswordRulesParserTest {

  static final String[] REAL_RULES = {
    "minlength: 8; maxlength: 63; required: lower; required: upper; required: digit; allowed: ascii-printable;",
    "minlength: 8; maxlength: 20; max-consecutive: 4; required: lower, upper; required: digit; allowed: [%&_?#=];",
    "minlength: 8; maxlength: 20; max-consecutive: 3; required: lower; required: upper; required: digit; "
      + "allowed: [-@#*()+={}/?~;,._];",
    "minlength: 8; maxlength: 20; max-consecutive: 3; required: lower, upper; required: digit, [!@#$%^&*()];",
    "minlength: 6; maxlength: 16;",
    "minlength: 8; required: lower; required: upper; required: digit; required: [-^!$%/()=?+#.,;:~*@{}_&[]];",
    "maxlength: 6; max-consecutive: 3; allowed: digit;",
    "minlength: 8; required: upper; required: digit; allowed: lower, special;",
    "minlength: 8; maxlength: 38; required: lower, upper; required: digit; allowed: [-äüöÄÜÖß!$%&/()=?+#,.:];",};

  private static PasswordRules rules(String input) {
    return PasswordRulesParser.parse(input).rules();
  }

  @Test
  void readsLengthsRunsAndGroups() {
    PasswordRules rules = rules(REAL_RULES[2]);
    assertEquals(8, rules.minLength());
    assertEquals(20, rules.maxLength());
    assertEquals(3, rules.maxConsecutive());
    assertEquals(List.of(CharacterSet.of(CharacterClass.LOWER), CharacterSet.of(CharacterClass.UPPER),
      CharacterSet.of(CharacterClass.DIGIT)), rules.required());
    // Required characters are allowed too, as the published parser copies them.
    assertEquals(Set.of(CharacterClass.LOWER, CharacterClass.UPPER, CharacterClass.DIGIT), rules.allowed().classes());
    assertEquals("#()*+,-./;=?@_{}~", rules.allowed().customCharacters());
  }

  @Test
  void nothingAllowedMeansEveryPrintableAsciiCharacter() {
    PasswordRules rules = rules(REAL_RULES[4]);
    assertEquals(CharacterSet.asciiPrintable(), rules.allowed());
    assertTrue(rules.required().isEmpty());
    assertNull(rules.maxConsecutive());
  }

  @Test
  void requiredWithoutAllowedAllowsOnlyTheRequiredCharacters() {
    PasswordRules rules = rules(REAL_RULES[3]);
    assertEquals(
      CharacterSet.of(List.of(CharacterClass.LOWER, CharacterClass.UPPER, CharacterClass.DIGIT), "!@#$%^&*()"),
      rules.allowed());
  }

  @Test
  void unicodeReadsAsAsciiPrintable() {
    assertEquals(CharacterSet.asciiPrintable(), rules("allowed: unicode;").allowed());
    assertEquals(CharacterSet.asciiPrintable(), rules("required: ascii-printable").required().get(0));
  }

  @Test
  void customSetsFollowThePublishedBracketRules() {
    // '[' is an ordinary member; ']]' at the end is a literal ']'.
    CharacterSet set = rules(REAL_RULES[5]).required().get(3);
    assertTrue(set.contains('[') && set.contains(']') && set.contains('-') && set.contains('&'));
    assertEquals(Set.of(']'), chars(rules("allowed: []];").allowed()));
    assertEquals(Set.of('-', 'a'), chars(rules("allowed: [-a];").allowed()));
  }

  @Test
  void skipsCharactersOutsidePrintableAsciiInsideCustomSetsWithANote() {
    PasswordRulesParser.Parsed parsed = PasswordRulesParser.parse(REAL_RULES[8]);
    assertEquals(List.of("skipped 7 characters outside printable ASCII in the custom set at character 79"),
      parsed.notes());
    assertTrue(parsed.rules().allowed().contains('$'));
  }

  @Test
  void skipsALateDashWithANote() {
    PasswordRulesParser.Parsed parsed = PasswordRulesParser.parse("allowed: [a-z];");
    assertEquals(Set.of('a', 'z'), chars(parsed.rules().allowed()));
    assertEquals(1, parsed.notes().size());
  }

  @Test
  void strictestLimitsWin() {
    PasswordRules rules = rules(
      "minlength: 6; minlength: 10; maxlength: 30; maxlength: 20; " + "max-consecutive: 4; max-consecutive: 2");
    assertEquals(10, rules.minLength());
    assertEquals(20, rules.maxLength());
    assertEquals(2, rules.maxConsecutive());
  }

  @Test
  void duplicateGroupsCountOnce() {
    assertEquals(1, rules("required: digit; required: [0123456789];").required().size());
  }

  @Test
  void whitespaceAndClassNameCaseAreFlexible() {
    assertEquals(rules("required: upper; minlength: 4"), rules("  required:Upper ;\n minlength:4 ;  "));
  }

  @ParameterizedTest
  @CsvSource(delimiter = '|', value = {"foo: 3|rules.unknown_property", "max-repeating: 2|rules.unsupported_property",
    "max-sequential: 3|rules.unsupported_property", "required: emoji|rules.unknown_class",
    "minlength 8|rules.expected_colon", "minlength: ;|rules.empty_value", "minlength: eight|rules.bad_number",
    "minlength: 0|rules.bad_number", "minlength: 1025|rules.bad_number",
    "minlength: 99999999999999999999|rules.bad_number", "max-consecutive: 0|rules.bad_number",
    "minlength: 8 9|rules.expected_separator", "allowed: upper,|rules.expected_value",
    "allowed: upper lower|rules.expected_separator", "allowed: [abc|rules.unclosed_set", "allowed: [];|rules.empty_set",
    "allowed: [ab]c]|rules.expected_separator", "minlength: 20; maxlength: 10|rules.length_conflict",
    "; minlength: 8|rules.expected_property", "mínlength: 8|rules.expected_colon",})
  void refusesMalformedRules(String input, String code) {
    PasswordRulesException error = assertThrows(PasswordRulesException.class, () -> PasswordRulesParser.parse(input));
    assertEquals(code, error.code(), error.getMessage());
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "   "})
  void refusesEmptyRules(String input) {
    assertEquals("rules.empty",
      assertThrows(PasswordRulesException.class, () -> PasswordRulesParser.parse(input)).code());
  }

  @Test
  void refusesOversizedInputAndTooManyGroups() {
    String long_ = "minlength: 8;" + " ".repeat(PasswordRulesParser.MAX_INPUT_LENGTH);
    assertEquals("rules.too_long",
      assertThrows(PasswordRulesException.class, () -> PasswordRulesParser.parse(long_)).code());
    StringBuilder groups = new StringBuilder();
    for (char c = 'a'; c <= 'i'; c++) {
      groups.append("required: [").append(c).append("]; ");
    }
    assertEquals("rules.too_many_groups",
      assertThrows(PasswordRulesException.class, () -> PasswordRulesParser.parse(groups.toString())).code());
  }

  @Test
  void countsGroupsAfterRemovingRepeatsAndImpliedGroups() {
    PasswordRules repeated = PasswordRulesParser.parse("required: upper; ".repeat(9)).rules();
    assertEquals(List.of(CharacterSet.of(CharacterClass.UPPER)), repeated.required());
    PasswordRules implied = PasswordRulesParser.parse("required: [ab]; required: [a]; allowed: lower").rules();
    assertEquals(1, implied.required().size());
    // The wider group's characters stay allowed.
    assertTrue(implied.allowed().characters().contains("b"));
  }

  @ParameterizedTest
  @ValueSource(strings = {"allowed: [abc; note: hunterTwoSecret", "hunterTwoSecret: 3", "hunterTwoSecret 3",
    "hunterTwoSecret: ;", "required: hunterTwoSecret", "allowed: upper, hunterTwoSecret", "minlength: hunterTwoSecret",
    "minlength: 8 hunterTwoSecret", "allowed: [ab]hunterTwoSecret]", "allowed: [hunterTwoSecret",
    "required: upper hunterTwoSecret"})
  void errorMessagesNeverEchoTheInput(String input) {
    PasswordRulesException error = assertThrows(PasswordRulesException.class, () -> PasswordRulesParser.parse(input));
    assertFalse(error.getMessage().contains("hunter"), error.getMessage());
    assertFalse(error.getMessage().contains("Secret"), error.getMessage());
  }

  @Test
  void runLimitsAboveTheSupportedRangeAreDroppedWithANote() {
    PasswordRulesParser.Parsed parsed = PasswordRulesParser.parse("max-consecutive: 40");
    assertNull(parsed.rules().maxConsecutive());
    assertEquals(1, parsed.notes().size());
  }

  @Test
  void everyRealRuleRoundTripsAndBuildsAWorkingPolicy() {
    PasswordPolicy account = PasswordPolicy.defaultPolicy();
    for (String input : REAL_RULES) {
      PasswordRules rules = rules(input);
      assertEquals(rules, rules(PasswordRulesWriter.write(rules)), input);
      PasswordRules.Converted converted = rules.toPolicy("keynest.site.example.com.2026-12-16", account);
      PasswordPolicy policy = converted.policy();
      assertTrue(policy.minLength() >= (rules.minLength() == null ? 1 : rules.minLength()), input);
      assertTrue(rules.maxLength() == null || policy.maxLength() <= rules.maxLength(), input);
      String sample = policy.effectiveAllowedCharacters();
      assertTrue(sample.chars().allMatch(rules.allowed()::contains), input);
    }
  }

  @Test
  void randomRulesRoundTrip() {
    Random random = new Random(20261216L);
    String printable = CharacterSet.asciiPrintable().characters();
    String[] classes = {"upper", "lower", "digit", "special", "ascii-printable", "unicode"};
    for (int run = 0; run < 2_000; run++) {
      StringBuilder input = new StringBuilder();
      int properties = 1 + random.nextInt(6);
      for (int p = 0; p < properties; p++) {
        switch (random.nextInt(5)) {
          case 0, 1 -> {
            input.append(random.nextBoolean() ? "required: " : "allowed: ");
            int values = 1 + random.nextInt(3);
            for (int v = 0; v < values; v++) {
              if (v > 0) {
                input.append(", ");
              }
              if (random.nextBoolean()) {
                input.append(classes[random.nextInt(classes.length)]);
              } else {
                StringBuilder custom = new StringBuilder();
                int size = 1 + random.nextInt(12);
                for (int i = 0; i < size; i++) {
                  char c = printable.charAt(random.nextInt(printable.length()));
                  if (c != '-' && c != ']') {
                    custom.append(c);
                  }
                }
                if (custom.isEmpty()) {
                  custom.append('x');
                }
                input.append('[').append(random.nextBoolean() ? "-" : "").append(custom)
                  .append(random.nextBoolean() ? "]]" : "]");
              }
            }
          }
          case 2 -> input.append("minlength: ").append(1 + random.nextInt(12));
          case 3 -> input.append("maxlength: ").append(12 + random.nextInt(60));
          default -> input.append("max-consecutive: ").append(1 + random.nextInt(16));
        }
        input.append("; ");
      }
      PasswordRules rules;
      try {
        rules = rules(input.toString());
      } catch (PasswordRulesException tooManyGroups) {
        continue;
      }
      String written = PasswordRulesWriter.write(rules);
      assertEquals(rules, rules(written), input + " -> " + written);
      assertEquals(written, PasswordRulesWriter.write(rules(written)));
    }
  }

  @Test
  void convertedPoliciesKeepNonConflictingAccountRules() {
    PasswordPolicy account = PasswordPolicy.defaultPolicy();
    PasswordRules.Converted converted = PasswordRulesParser.parseToPolicy(REAL_RULES[1], "keynest.site.x", account);
    PasswordPolicy policy = converted.policy();
    // Site max 20 wins; the account's 16 still fits inside it.
    assertEquals(16, policy.minLength());
    assertEquals(20, policy.maxLength());
    assertEquals(4, policy.maxConsecutive());
    assertEquals(account.bannedSubstrings(), policy.bannedSubstrings());
    assertTrue(
      converted.fromAccount().containsAll(
        List.of("minLength", "bannedSubstrings", "forbidUsernameSubstring", "excludeAmbiguous", "forbidWhitespace")),
      converted.fromAccount().toString());
    assertTrue(!converted.fromAccount().contains("maxLength"));
    assertTrue(PasswordRules.ACCOUNT_FIELDS.containsAll(converted.fromAccount()));
    // The site allows every character type, so the account's type rules stay.
    assertTrue(policy.requireUpper() && policy.requireLower() && policy.requireDigit() && policy.requireSymbol());
    assertEquals(3, policy.minCategories());
    assertTrue(converted.fromAccount().containsAll(List.of("requireUpper", "requireSymbol", "minCategories")));
    assertEquals(List.of(), converted.notKept());
    assertTrue(PasswordValidator.validate("Abcdefgh2%&_?#=x", policy).valid());
    assertEquals(List.of("password.char_not_allowed"),
      PasswordValidator.validate("Abcdefgh2%&_?#=!", policy).violations());
  }

  @Test
  void convertedPoliciesFitTheAccountLengthInsideShortSiteLimits() {
    PasswordPolicy policy = PasswordRulesParser
      .parseToPolicy(REAL_RULES[6], "keynest.site.x", PasswordPolicy.defaultPolicy()).policy();
    assertEquals(6, policy.minLength());
    assertEquals(6, policy.maxLength());
  }

  @Test
  void convertedPoliciesListTheAccountRulesThatGaveWay() {
    PasswordRules.Converted converted = PasswordRulesParser.parseToPolicy(REAL_RULES[6], "keynest.site.x",
      PasswordPolicy.defaultPolicy());
    PasswordPolicy policy = converted.policy();
    // Digits only: the digit rule stays, the other type rules cannot, and one category is all the site allows.
    assertTrue(policy.requireDigit() && !policy.requireUpper() && !policy.requireLower() && !policy.requireSymbol());
    assertEquals(1, policy.minCategories());
    assertEquals(List.of("minLength", "requireUpper", "requireLower", "requireSymbol", "minCategories"),
      converted.notKept());
    assertTrue(PasswordRules.ACCOUNT_FIELDS.containsAll(converted.notKept()));
  }

  @Test
  void convertedPoliciesKeepTheStricterRunLimitAndDropTheAccountCharacterSets() {
    PasswordPolicy account = PasswordPolicy.builder().id("account").minLength(12).maxLength(64).maxConsecutive(2)
      .characterRules(new CharacterRules(CharacterSet.asciiPrintable(), List.of(CharacterSet.of(List.of(), "#"))))
      .build();
    PasswordRules.Converted converted = PasswordRulesParser.parseToPolicy("max-consecutive: 4; required: lower",
      "keynest.site.x", account);
    assertEquals(2, converted.policy().maxConsecutive());
    assertTrue(converted.fromAccount().contains("maxConsecutive"), converted.fromAccount().toString());
    assertTrue(converted.notKept().contains("characterSets"), converted.notKept().toString());
    assertTrue(PasswordRules.ACCOUNT_FIELDS.containsAll(converted.fromAccount()));
    assertTrue(PasswordRules.ACCOUNT_FIELDS.containsAll(converted.notKept()));
  }

  @Test
  void convertedPoliciesDropARunLimitNoPasswordCouldMeet() {
    PasswordPolicy account = PasswordPolicy.builder().id("account").minLength(8).maxLength(64).maxConsecutive(1)
      .excludeAmbiguous(false).build();
    PasswordRules.Converted converted = PasswordRulesParser.parseToPolicy("allowed: [a]; minlength: 4",
      "keynest.site.x", account);
    assertEquals(null, converted.policy().maxConsecutive());
    assertTrue(converted.notKept().contains("maxConsecutive"), converted.notKept().toString());
    assertTrue(!converted.fromAccount().contains("maxConsecutive"));
  }

  @Test
  void convertedPoliciesListAnAccountMaximumBelowTheSiteMinimum() {
    PasswordPolicy account = PasswordPolicy.builder().id("account").minLength(8).maxLength(12).build();
    PasswordRules.Converted converted = PasswordRulesParser.parseToPolicy("minlength: 20; maxlength: 30",
      "keynest.site.x", account);
    assertEquals(30, converted.policy().maxLength());
    assertTrue(converted.notKept().contains("maxLength"), converted.notKept().toString());
  }

  @Test
  void rulesRefuseValuesTheLanguageCannotWrite() {
    CharacterSet any = CharacterSet.asciiPrintable();
    assertThrows(IllegalArgumentException.class, () -> new PasswordRules(any, List.of(), 0, null, null));
    assertThrows(IllegalArgumentException.class, () -> new PasswordRules(any, List.of(), null, 1_025, null));
    assertThrows(IllegalArgumentException.class, () -> new PasswordRules(any, List.of(), 10, 9, null));
    assertThrows(IllegalArgumentException.class, () -> new PasswordRules(any, List.of(), null, null, 17));
    assertThrows(IllegalArgumentException.class, () -> new PasswordRules(any, List.of(), null, null, 0));
    List<CharacterSet> nine = new java.util.ArrayList<>();
    for (char c = 'a'; c <= 'i'; c++) {
      nine.add(CharacterSet.of(List.of(), String.valueOf(c)));
    }
    assertThrows(IllegalArgumentException.class, () -> new PasswordRules(any, nine, null, null, null));
  }

  @Test
  void writingAPolicyDropsGroupsAnotherGroupImplies() {
    // requireUpper and an "upper" group say the same thing; a group holding all of another adds nothing.
    List<CharacterSet> groups = new java.util.ArrayList<>(List.of(CharacterSet.of(CharacterClass.UPPER),
      CharacterSet.of(List.of(CharacterClass.UPPER, CharacterClass.DIGIT), "")));
    for (char c = 'a'; c <= 'f'; c++) {
      groups.add(CharacterSet.of(List.of(), String.valueOf(c)));
    }
    PasswordPolicy policy = PasswordPolicy.builder().minLength(9).maxLength(20).requireUpper(true).requireLower(false)
      .requireDigit(false).requireSymbol(false).minCategories(0).excludeAmbiguous(false).bannedRegexes(List.of())
      .characterRules(new dev.keynest.policy.charset.CharacterRules(CharacterSet.asciiPrintable(), groups)).build();
    PasswordRules written = rules(PasswordRulesWriter.write(policy).rules());
    // Nine groups before (the flag, the two upper groups, six letters); seven once repeats and implied groups go.
    assertEquals(7, written.required().size());
    assertTrue(written.required().contains(CharacterSet.of(CharacterClass.UPPER)));
  }

  @Test
  void writingAVersionOnePolicyListsItsWiderAlphabet() {
    assertTrue(PasswordRulesWriter.write(PasswordPolicy.defaultPolicy()).notCarried().contains("allowedCharacters"));
  }

  @Test
  void convertedPoliciesDropAmbiguousExclusionOnlyWhenTheSiteNeedsIt() {
    PasswordRules.Converted converted = PasswordRulesParser.parseToPolicy("required: [0O]; allowed: lower",
      "keynest.site.x", PasswordPolicy.defaultPolicy());
    assertTrue(!converted.policy().excludeAmbiguous());
    assertTrue(!converted.fromAccount().contains("excludeAmbiguous"));
    assertThrows(IllegalArgumentException.class,
      () -> PasswordRulesParser.parseToPolicy("minlength: 8; max-consecutive: 1; allowed: [7]", "keynest.site.x",
        PasswordPolicy.defaultPolicy()));
  }

  private static Set<Character> chars(CharacterSet set) {
    return set.characters().chars().mapToObj(c -> (char) c).collect(java.util.stream.Collectors.toSet());
  }
}
