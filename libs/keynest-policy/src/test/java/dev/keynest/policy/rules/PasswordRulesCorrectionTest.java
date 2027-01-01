package dev.keynest.policy.rules;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.keynest.policy.PasswordPolicy;
import dev.keynest.policy.charset.CharacterClass;
import dev.keynest.policy.charset.CharacterRules;
import dev.keynest.policy.charset.CharacterSet;
import dev.keynest.policy.rules.PasswordRulesCorrection.Corrected;
import dev.keynest.policy.rules.PasswordRulesCorrection.GaveWay;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** ADR-0046 §3: what a website's error adds to the rules in use. */
class PasswordRulesCorrectionTest {
  private static final String ANY = "allowed: ascii-printable;";
  private static final String PUNCTUATION = "!\"#$%&'()*+,-./:;<=>?@[\\]^_`{|}~";
  private static final PasswordPolicy ACCOUNT = PasswordPolicy.defaultPolicy();

  @ParameterizedTest
  @CsvSource(delimiter = '|', quoteCharacter = '\u0001', value = {
    // The stricter of each length and of the repeat limit, and the characters that both allow.
    "allowed: ascii-printable;|allowed: ascii-printable; maxlength: 18;|allowed: ascii-printable; maxlength: 18;",
    "allowed: ascii-printable; minlength: 8; maxlength: 20;|allowed: ascii-printable; minlength: 6; maxlength: 16;"
      + "|allowed: ascii-printable; minlength: 8; maxlength: 16;",
    "allowed: ascii-printable; max-consecutive: 3;|allowed: ascii-printable; max-consecutive: 2;"
      + "|allowed: ascii-printable; max-consecutive: 2;",
    "allowed: upper, lower, digit, [!#$];|allowed: upper, lower, digit, [#$%];|allowed: upper, lower, digit, [#$];",
    "required: upper; allowed: ascii-printable;|required: digit; allowed: ascii-printable;"
      + "|required: digit; required: upper; allowed: ascii-printable;",
    // A group that another one covers goes, so the rules read back the same.
    "required: upper; allowed: ascii-printable;|required: upper, lower; allowed: ascii-printable;"
      + "|required: upper; allowed: ascii-printable;"})
  void aCorrectionNarrowsTheRules(String current, String error, String expected) {
    Corrected corrected = correct(current, error);
    assertEquals(rules(expected), corrected.rules());
    assertEquals(Set.of(), corrected.gaveWay());
  }

  @ParameterizedTest
  @CsvSource(delimiter = '|', quoteCharacter = '\u0001', value = {
    "LENGTH|allowed: ascii-printable; minlength: 6; maxlength: 10;|allowed: ascii-printable; minlength: 12;"
      + "|allowed: ascii-printable; minlength: 12;",
    "LENGTH|allowed: ascii-printable; minlength: 20;|allowed: ascii-printable; minlength: 8; maxlength: 16;"
      + "|allowed: ascii-printable; minlength: 8; maxlength: 16;",
    "CHARACTERS|allowed: digit;|allowed: upper, lower;|allowed: upper, lower;",
    "CHARACTERS|allowed: digit, [ ];|allowed: lower, [ ];|allowed: lower, [ ];",
    "SYMBOLS|allowed: upper, lower, digit, [!#];|allowed: upper, lower, digit, [$@];"
      + "|allowed: upper, lower, digit, [$@];",
    "NOW_ALLOWED|allowed: digit;|required: upper, lower; allowed: ascii-printable;"
      + "|required: upper, lower; allowed: upper, lower, digit;",
    "REQUIRED|required: special; allowed: ascii-printable;|allowed: upper, lower, digit;|allowed: upper, lower, digit;",
    "REQUIRED|required: [ #]; allowed: ascii-printable;|allowed: upper, lower, digit, [ !$];"
      + "|allowed: upper, lower, digit, [ !$];",
    "ALL|required: upper; required: lower; required: digit; allowed: ascii-printable;"
      + "|allowed: ascii-printable; maxlength: 2;|allowed: ascii-printable; maxlength: 2;"})
  void theErrorWinsWhereBothCantBeTrue(GaveWay gaveWay, String current, String error, String expected) {
    Corrected corrected = correct(current, error);
    assertEquals(rules(expected), corrected.rules());
    assertEquals(Set.of(gaveWay), corrected.gaveWay());
  }

  @Test
  void aForbiddenSymbolLeavesTheRequiredOnesToo() {
    String rest = PUNCTUATION.replace("#", "");
    PasswordRules error = new PasswordRules(
      CharacterSet.of(List.of(CharacterClass.UPPER, CharacterClass.LOWER, CharacterClass.DIGIT), rest), List.of(), null,
      null, null);
    PasswordRules corrected = PasswordRulesCorrection
      .correct(rules("required: special; allowed: ascii-printable;"), error, ACCOUNT).rules();
    assertFalse(corrected.allowed().contains('#'));
    assertEquals(List.of(CharacterSet.of(List.of(), rest)), corrected.required());
  }

  @Test
  void aSpaceNeverCountsAsTheSymbolAndNeverComesBack() {
    PasswordRules none = correct("allowed: upper, lower, digit;", "required: special; allowed: ascii-printable;")
      .rules();
    assertFalse(none.allowed().contains(' '));
    assertTrue(none.allowed().contains('!'));
    // The old rules took a space for the symbol; the website doesn't, so the same error isn't met again.
    PasswordRules again = correct("required: special; allowed: ascii-printable;",
      "required: special; allowed: ascii-printable;").rules();
    assertEquals(List.of(CharacterSet.of(List.of(), PUNCTUATION)), again.required());
    assertTrue(again.allowed().contains(' '));
    PasswordRules letters = correct("allowed: digit;", "required: special; allowed: special;").rules();
    assertFalse(letters.allowed().contains(' '));
  }

  @Test
  void anErrorNoPasswordCanMeetIsRefused() {
    assertThrows(IllegalArgumentException.class,
      () -> correct(ANY, "required: upper; required: lower; required: digit; allowed: ascii-printable; maxlength: 2;"));
  }

  @Test
  void moreThanEightRequiredGroupsLeaveOnlyTheErrors() {
    StringBuilder eight = new StringBuilder("allowed: ascii-printable;");
    for (char symbol : "!#$%&*+=".toCharArray())
      eight.append(" required: [").append(symbol).append("];");
    Corrected corrected = correct(eight.toString(), "required: [@]; allowed: ascii-printable;");
    assertEquals(rules("required: [@]; allowed: ascii-printable;"), corrected.rules());
    assertEquals(Set.of(GaveWay.ALL), corrected.gaveWay());
  }

  @Test
  void anItemWithoutRulesStartsFromTheAccountsCharacterSets() {
    assertEquals(rules(ANY), PasswordRulesCorrection.startingFrom(ACCOUNT));
    PasswordPolicy account = PasswordPolicy.builder().id("account").minLength(12).maxLength(64)
      .characterRules(new CharacterRules(
        CharacterSet.of(List.of(CharacterClass.UPPER, CharacterClass.LOWER, CharacterClass.DIGIT), "-_"),
        List.of(CharacterSet.of(CharacterClass.DIGIT))))
      .build();
    PasswordRules start = PasswordRulesCorrection.startingFrom(account);
    PasswordRules corrected = PasswordRulesCorrection
      .correct(start, rules("allowed: ascii-printable; maxlength: 18;"), account).rules();
    assertEquals(rules("required: digit; allowed: upper, lower, digit, [-_]; maxlength: 18;"), corrected);
  }

  /** Every result is inside the error's rules, inside the old ones unless something gave way, and reads back equal. */
  @Test
  void holdsForRandomRules() {
    Random random = new Random(46);
    int narrowed = 0;
    int refused = 0;
    for (int i = 0; i < 20_000; i++) {
      PasswordRules current = random(random);
      PasswordRules error = random(random);
      Corrected corrected;
      try {
        corrected = PasswordRulesCorrection.correct(current, error, ACCOUNT);
      } catch (IllegalArgumentException impossible) {
        refused++;
        continue;
      }
      PasswordRules result = corrected.rules();
      String written = PasswordRulesWriter.write(result);
      PasswordRulesParser.Parsed again = PasswordRulesParser.parse(written);
      assertEquals(result, again.rules(), written);
      assertEquals(List.of(), again.notes(), written);
      assertTrue(within(result, error), written);
      if (corrected.gaveWay().isEmpty()) {
        narrowed++;
        assertTrue(within(result, current), written);
      }
      assertTrue(current.allowed().contains(' ') || !result.allowed().contains(' '), written);
      result.toPolicy("test", ACCOUNT);
    }
    assertTrue(narrowed > 5_000, "too few plain corrections: " + narrowed);
    assertTrue(refused < 200, "too many refused: " + refused);
  }

  /** Whether every password that meets {@code inner} meets {@code outer}. */
  private static boolean within(PasswordRules inner, PasswordRules outer) {
    return inner.allowed().equals(inner.allowed().intersect(outer.allowed()))
      && outer.required().stream()
        .allMatch(group -> inner.required().stream().anyMatch(own -> own.equals(own.intersect(group))))
      && (outer.minLength() == null || inner.minLength() != null && inner.minLength() >= outer.minLength())
      && (outer.maxLength() == null || inner.maxLength() != null && inner.maxLength() <= outer.maxLength())
      && (outer.maxConsecutive() == null
        || inner.maxConsecutive() != null && inner.maxConsecutive() <= outer.maxConsecutive());
  }

  private static PasswordRules random(Random random) {
    List<CharacterClass> classes = new ArrayList<>();
    for (CharacterClass one : CharacterClass.values()) {
      if (random.nextInt(4) > 0)
        classes.add(one);
    }
    Set<Character> custom = new java.util.TreeSet<>();
    for (int i = random.nextInt(6); i > 0 || classes.isEmpty() && custom.isEmpty(); i--)
      custom.add(PUNCTUATION.charAt(random.nextInt(PUNCTUATION.length())));
    List<CharacterSet> required = new ArrayList<>();
    for (int i = random.nextInt(3); i > 0; i--) {
      List<CharacterClass> group = new ArrayList<>();
      for (CharacterClass one : CharacterClass.values()) {
        if (random.nextInt(4) == 0)
          group.add(one);
      }
      if (!group.isEmpty())
        required.add(CharacterSet.of(group, ""));
    }
    Integer min = random.nextBoolean() ? 1 + random.nextInt(20) : null;
    Integer max = random.nextBoolean() ? (min == null ? 1 : min) + random.nextInt(20) : null;
    StringBuilder symbols = new StringBuilder();
    custom.forEach(symbols::append);
    return new PasswordRules(CharacterSet.of(classes, symbols.toString()), required, min, max,
      random.nextInt(4) == 0 ? 1 + random.nextInt(5) : null);
  }

  private static Corrected correct(String current, String error) {
    return PasswordRulesCorrection.correct(rules(current), rules(error), ACCOUNT);
  }

  private static PasswordRules rules(String text) {
    return PasswordRulesParser.parse(text).rules();
  }
}
