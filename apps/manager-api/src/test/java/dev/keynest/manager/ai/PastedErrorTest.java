package dev.keynest.manager.ai;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/** ADR-0046 §4: which pasted errors may go out, with the examples that Manager Web's own check is tested with. */
class PastedErrorTest {
  private static final Path EXAMPLES = Path.of("../manager-web/src/app/pages/vault/read-error-examples.json");

  private static JsonNode examples(String kind) throws Exception {
    return AiJson.MAPPER.readTree(Files.readString(EXAMPLES)).path(kind);
  }

  @Test
  void refusesEveryExampleWithAnAddressAndNoOther() throws Exception {
    assertThat(examples("refused")).isNotEmpty()
      .allSatisfy(text -> assertThat(PastedError.acceptable(text.textValue())).as(text.textValue()).isFalse());
    assertThat(examples("accepted")).isNotEmpty()
      .allSatisfy(text -> assertThat(PastedError.acceptable(text.textValue())).as(text.textValue()).isTrue());
  }

  @Test
  void refusesBlankLongAndDelimiterText() {
    assertThat(PastedError.acceptable("x".repeat(1_000))).isTrue();
    for (String text : new String[]{null, "", "  \n", "x".repeat(1_001), "KEYNEST_DATA>>> and more", "a\u0000b"})
      assertThat(PastedError.acceptable(text)).isFalse();
  }

  /** A long text built to make the patterns work hard is still answered at once. */
  @Test
  void staysQuickOnTextMadeToBeSlow() {
    for (String part : new String[]{"a.", "a-", "1.a", "a@", "a._%+'-", "www.", "a+"}) {
      String text = part.repeat(1_000 / part.length());
      assertThat(org.assertj.core.api.Assertions.catchThrowable(() -> org.junit.jupiter.api.Assertions
        .assertTimeoutPreemptively(java.time.Duration.ofSeconds(2), () -> PastedError.holdsAddress(text)))).as(part)
        .isNull();
    }
  }
}
