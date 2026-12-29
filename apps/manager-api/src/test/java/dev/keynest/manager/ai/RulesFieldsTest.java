package dev.keynest.manager.ai;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** ADR-0039 §7: the rules Keynest writes from a provider's fields, for answers written the way a model writes them. */
class RulesFieldsTest {
  private static RulesFields fields(Integer min, Integer max, RulesFields.Use upper, RulesFields.Use lower,
    RulesFields.Use digit, RulesFields.Use symbol, boolean letter, boolean digitOrSymbol, RulesFields.Symbols symbols,
    String list, String requiredList, RulesFields.Spaces spaces) {
    return new RulesFields(true, min, max, upper, lower, digit, symbol, letter, digitOrSymbol, symbols, list,
      requiredList, spaces, null);
  }

  private static final RulesFields.Use A = RulesFields.Use.ALLOWED;
  private static final RulesFields.Use R = RulesFields.Use.REQUIRED;
  private static final RulesFields.Use N = RulesFields.Use.NOT_ALLOWED;

  private static String written(RulesFields fields) {
    return AiRulesSuggestionService.checked(fields.toRules());
  }

  @Test
  void aForbiddenListWrittenWithSpacesKeepsTheSpaceUnlessSpacesAreForbidden() {
    var ucl = fields(10, 30, A, A, A, A, false, false, RulesFields.Symbols.ANY_EXCEPT_LISTED, "~ : | £ \\", null,
      RulesFields.Spaces.NOT_MENTIONED);
    assertThat(written(ucl))
      .isEqualTo("allowed: upper, lower, digit, [- !\"#$%&'()*+,./;<=>?@[^_`{}]]; minlength: 10; maxlength: 30;");
    var noSpaces = fields(10, 30, A, A, A, A, false, false, RulesFields.Symbols.ANY_EXCEPT_LISTED, "~ : | \\", null,
      RulesFields.Spaces.NOT_ALLOWED);
    assertThat(written(noSpaces)).doesNotContain("[- ");
  }

  @Test
  void quotationMarksAroundASymbolAreKeptOnlyIfTheModelCopiesThem() {
    var clean = fields(8, null, A, A, A, A, false, false, RulesFields.Symbols.ANY_EXCEPT_LISTED, "_", null,
      RulesFields.Spaces.NOT_MENTIONED);
    assertThat(written(clean)).contains("\"").doesNotContain("_");
  }

  @Test
  void aRequiredDigitOrSymbolIsKeptBesideTheEitherOneFlag() {
    var both = fields(8, null, A, A, R, R, false, true, RulesFields.Symbols.ANY, null, null,
      RulesFields.Spaces.NOT_MENTIONED);
    assertThat(written(both)).isEqualTo("required: digit; required: special; allowed: ascii-printable; minlength: 8;");
    var either = fields(8, null, A, A, A, A, false, true, RulesFields.Symbols.ONLY_LISTED, "!#", null,
      RulesFields.Spaces.NOT_MENTIONED);
    assertThat(written(either)).isEqualTo("required: digit, [!#]; allowed: upper, lower, digit, [!#]; minlength: 8;");
  }

  @Test
  void lettersNumbersAndSpacesWithNoSymbolsAllowTheSpace() {
    var spaced = fields(8, null, A, A, A, N, false, false, RulesFields.Symbols.ANY, null, null,
      RulesFields.Spaces.ALLOWED);
    assertThat(written(spaced)).isEqualTo("allowed: upper, lower, digit, [ ]; minlength: 8;");
  }

  @Test
  void aRequiredSymbolFromAListOfOnlySpacesOrNothingIsContradictory() {
    var nothing = fields(8, null, A, A, A, R, false, false, RulesFields.Symbols.ONLY_LISTED, "é", null,
      RulesFields.Spaces.ALLOWED);
    assertThat(nothing.toRules()).isNull();
  }

  @Test
  void fieldsThatSayNothingAreNoRules() {
    var empty = fields(null, null, A, A, A, A, false, false, RulesFields.Symbols.ANY, null, null,
      RulesFields.Spaces.NOT_MENTIONED);
    assertThat(empty.saysNothing()).isTrue();
    assertThat(
      fields(8, null, A, A, A, A, false, false, RulesFields.Symbols.ANY, null, null, RulesFields.Spaces.NOT_MENTIONED)
        .saysNothing())
      .isFalse();
  }
}
