package dev.keynest.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import org.junit.jupiter.api.Test;

class ArgumentsTest {
  @Test
  void everythingAfterTheTwoDashesBelongsToTheCommand() throws RunFailure {
    var parsed = Arguments.parse("run", "--token-file", "a b", "--no-masking", "--", "npm", "--masking", "--", "");
    assertEquals(new Arguments(Arguments.Mode.RUN, "a b", false, List.of("npm", "--masking", "--", "")), parsed);
    assertEquals(new Arguments(Arguments.Mode.RUN, "f", true, List.of("x")),
      Arguments.parse("run", "--token-file=f", "--masking", "x"));
    assertNull(Arguments.parse("run", "--", "x").masking());
  }

  @Test
  void helpAndVersion() throws RunFailure {
    for (String[] help : new String[][]{{}, {"--help"}, {"-h"}, {"help"}, {"run", "--help"},
      {"run", "--masking", "-h"}})
      assertEquals(Arguments.Mode.HELP, Arguments.parse(help).mode());
    assertEquals(Arguments.Mode.VERSION, Arguments.parse("--version").mode());
    assertEquals(List.of("x", "--help"), Arguments.parse("run", "--", "x", "--help").command());
  }

  @Test
  void aMistakeStartsNothingAndNeverRepeatsWhatWasTyped() {
    String token = "keynest_run_" + "s".repeat(43);
    for (String[] wrong : new String[][]{{"start"}, {"run"}, {"run", "--"}, {"run", "--token-file"},
      {"run", "--token-file", ""}, {"run", "--token-file="}, {"run", "--token=" + token, "--", "x"}, {token}}) {
      var failure = assertThrows(RunFailure.class, () -> Arguments.parse(wrong));
      assertEquals(125, failure.exitCode());
      assertFalse(failure.getMessage().contains(token));
    }
  }
}
