package dev.keynest.manager.ai;

import dev.keynest.manager.policy.CheckedRules;
import dev.keynest.manager.policy.StatedRules;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** ADR-0039 §7: the rules Keynest writes from a provider's fields, for answers written the way a model writes them. */
class RulesFieldsTest {
  private static StatedRules fields(Integer min, Integer max, StatedRules.Use upper, StatedRules.Use lower,
    StatedRules.Use digit, StatedRules.Use symbol, boolean letter, boolean digitOrSymbol, StatedRules.Symbols symbols,
    String list, String requiredList, StatedRules.Spaces spaces) {
    return new StatedRules(true, min, max, upper, lower, digit, symbol, letter, digitOrSymbol, symbols, list,
      requiredList, spaces, null);
  }

  private static final StatedRules.Use A = StatedRules.Use.ALLOWED;
  private static final StatedRules.Use R = StatedRules.Use.REQUIRED;
  private static final StatedRules.Use N = StatedRules.Use.NOT_ALLOWED;

  private static String written(StatedRules fields) {
    return CheckedRules.canonical(fields.toRules());
  }

  @Test
  void aForbiddenListWrittenWithSpacesKeepsTheSpaceUnlessSpacesAreForbidden() {
    var ucl = fields(10, 30, A, A, A, A, false, false, StatedRules.Symbols.ANY_EXCEPT_LISTED, "~ : | £ \\", null,
      StatedRules.Spaces.NOT_MENTIONED);
    assertThat(written(ucl))
      .isEqualTo("allowed: upper, lower, digit, [- !\"#$%&'()*+,./;<=>?@[^_`{}]]; minlength: 10; maxlength: 30;");
    var noSpaces = fields(10, 30, A, A, A, A, false, false, StatedRules.Symbols.ANY_EXCEPT_LISTED, "~ : | \\", null,
      StatedRules.Spaces.NOT_ALLOWED);
    assertThat(written(noSpaces)).doesNotContain("[- ");
  }

  @Test
  void quotationMarksAroundASymbolAreKeptOnlyIfTheModelCopiesThem() {
    var clean = fields(8, null, A, A, A, A, false, false, StatedRules.Symbols.ANY_EXCEPT_LISTED, "_", null,
      StatedRules.Spaces.NOT_MENTIONED);
    assertThat(written(clean)).contains("\"").doesNotContain("_");
  }

  @Test
  void aRequiredDigitOrSymbolIsKeptBesideTheEitherOneFlag() {
    var both = fields(8, null, A, A, R, R, false, true, StatedRules.Symbols.ANY, null, null,
      StatedRules.Spaces.NOT_MENTIONED);
    assertThat(written(both)).isEqualTo("required: digit; required: special; allowed: ascii-printable; minlength: 8;");
    var either = fields(8, null, A, A, A, A, false, true, StatedRules.Symbols.ONLY_LISTED, "!#", null,
      StatedRules.Spaces.NOT_MENTIONED);
    assertThat(written(either)).isEqualTo("required: digit, [!#]; allowed: upper, lower, digit, [!#]; minlength: 8;");
  }

  @Test
  void lettersNumbersAndSpacesWithNoSymbolsAllowTheSpace() {
    var spaced = fields(8, null, A, A, A, N, false, false, StatedRules.Symbols.ANY, null, null,
      StatedRules.Spaces.ALLOWED);
    assertThat(written(spaced)).isEqualTo("allowed: upper, lower, digit, [ ]; minlength: 8;");
  }

  @Test
  void aRequiredSymbolFromAListOfOnlySpacesOrNothingIsContradictory() {
    var nothing = fields(8, null, A, A, A, R, false, false, StatedRules.Symbols.ONLY_LISTED, "é", null,
      StatedRules.Spaces.ALLOWED);
    assertThat(nothing.toRules()).isNull();
  }

  @Test
  void fieldsThatSayNothingAreNoRules() {
    var empty = fields(null, null, A, A, A, A, false, false, StatedRules.Symbols.ANY, null, null,
      StatedRules.Spaces.NOT_MENTIONED);
    assertThat(empty.saysNothing()).isTrue();
    assertThat(
      fields(8, null, A, A, A, A, false, false, StatedRules.Symbols.ANY, null, null, StatedRules.Spaces.NOT_MENTIONED)
        .saysNothing())
      .isFalse();
  }
}
