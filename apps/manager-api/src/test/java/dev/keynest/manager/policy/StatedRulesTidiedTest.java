package dev.keynest.manager.policy;

import static org.assertj.core.api.Assertions.assertThat;

import dev.keynest.manager.policy.StatedRules.Spaces;
import dev.keynest.manager.policy.StatedRules.Symbols;
import dev.keynest.manager.policy.StatedRules.Use;
import java.util.Random;
import org.junit.jupiter.api.Test;

/** ADR-0046 §4: the fields as the form shows them say exactly what the provider's fields said, without its words. */
class StatedRulesTidiedTest {
  private static StatedRules symbols(Use symbol, boolean either, Symbols which, String list, String required) {
    return new StatedRules(true, null, 20, Use.ALLOWED, Use.ALLOWED, Use.ALLOWED, symbol, false, either, which, list,
      required, Spaces.NOT_MENTIONED, null);
  }

  @Test
  void listsHoldOnlySymbolsOnceAndOnlyWhereTheyCount() {
    var tidied = symbols(Use.REQUIRED, false, Symbols.ONLY_LISTED, "use these: # % # and %\u00e9\u2019", "click # here")
      .tidied();
    assertThat(tidied.symbolsList()).isEqualTo("#%:");
    assertThat(tidied.requiredSymbolsList()).isEqualTo("#");
    assertThat(symbols(Use.ALLOWED, false, Symbols.ANY, "#%", "#").tidied())
      .isEqualTo(symbols(Use.ALLOWED, false, Symbols.ANY, null, null));
    assertThat(symbols(Use.NOT_ALLOWED, true, Symbols.ONLY_LISTED, "#%", "#").tidied())
      .isEqualTo(symbols(Use.NOT_ALLOWED, true, Symbols.ANY, null, null));
    assertThat(symbols(Use.ALLOWED, false, Symbols.ANY_EXCEPT_LISTED, "none", null).tidied().saysNothing()).isFalse();
    assertThat(symbols(Use.ALLOWED, false, Symbols.ANY_EXCEPT_LISTED, "none", null).tidied())
      .isEqualTo(symbols(Use.ALLOWED, false, Symbols.ANY, null, null));
    assertThat(symbols(Use.ALLOWED, false, Symbols.ONLY_LISTED, null, null).tidied())
      .isEqualTo(symbols(Use.NOT_ALLOWED, false, Symbols.ANY, null, null));
    assertThat(symbols(Use.REQUIRED, false, Symbols.ONLY_LISTED, "", null).tidied().toRules()).isNull();
  }

  @Test
  void tidiedFieldsGiveTheSameRulesForAnyFields() {
    Random random = new Random(46);
    String[] lists = {null, "", "#", "#%&", "abc", "!@#$ and .", StatedRules.PUNCTUATION, " "};
    int written = 0;
    for (int i = 0; i < 50_000; i++) {
      var fields = new StatedRules(true, random.nextInt(3) == 0 ? random.nextInt(30) : null,
        random.nextInt(3) == 0 ? random.nextInt(40) : null, pick(random, Use.values()), pick(random, Use.values()),
        pick(random, Use.values()), pick(random, Use.values()), random.nextInt(4) == 0, random.nextInt(4) == 0,
        pick(random, Symbols.values()), pick(random, lists), pick(random, lists), pick(random, Spaces.values()),
        random.nextInt(5) == 0 ? random.nextInt(20) : null);
      var tidied = fields.tidied();
      assertThat(canonical(tidied)).as(fields.toString()).isEqualTo(canonical(fields));
      assertThat(tidied.tidied()).isEqualTo(tidied);
      written += canonical(fields) == null ? 0 : 1;
    }
    assertThat(written).isGreaterThan(5_000);
  }

  private static String canonical(StatedRules fields) {
    String rules = fields.toRules();
    return rules == null ? null : CheckedRules.canonical(rules);
  }

  private static <T> T pick(Random random, T[] values) {
    return values[random.nextInt(values.length)];
  }
}
