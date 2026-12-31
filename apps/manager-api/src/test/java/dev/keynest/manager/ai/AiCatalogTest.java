package dev.keynest.manager.ai;

import static org.assertj.core.api.Assertions.assertThat;

import dev.keynest.manager.config.AiOffer;
import dev.keynest.manager.config.AiProperties;
import java.net.URI;
import java.time.LocalDate;
import java.util.List;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

/** ADR-0042 §3, §5 and §6: which providers are offered, with which model, label and data notice. */
@ExtendWith(OutputCaptureExtension.class)
class AiCatalogTest {
  private static List<AiOffer.Provider> offered(Consumer<AiProperties> settings) {
    var properties = new AiProperties();
    properties.setEnabled(true);
    settings.accept(properties);
    try (var openai = new OpenAiProvider(properties);
      var anthropic = new AnthropicProvider(properties);
      var gemini = new GeminiProvider(properties)) {
      return new AiCatalog(properties, List.of(gemini, openai, anthropic)).providers();
    }
  }

  @Test
  void offersNothingUntilTheOperatorNamesAProviderOrItsModel() {
    assertThat(offered(properties -> {
    })).isEmpty();
    assertThat(offered(properties -> {
      properties.setEnabled(false);
      properties.setProviders(List.of("openai", "gemini"));
    })).isEmpty();
  }

  @Test
  void aNamedProviderUsesItsReviewedModelAndOnlyTheTriedPairSaysSo() {
    var providers = offered(properties -> properties.setProviders(List.of(" Gemini", "openai", "openai", "")));
    assertThat(providers).extracting(AiOffer.Provider::id).containsExactly("openai", "gemini");
    assertThat(providers).extracting(AiOffer.Provider::model).containsExactly("gpt-6-luna", "gemini-3.5-flash-lite");
    assertThat(providers).extracting(AiOffer.Provider::tried).containsExactly(false, true);
  }

  @Test
  void aModelSettingReplacesTheReviewedOneAndStillTurnsItsProviderOnAlone() {
    var alone = offered(properties -> properties.setGeminiModel("gemini-2.5-flash"));
    assertThat(alone).extracting(AiOffer.Provider::id).containsExactly("gemini");
    assertThat(alone.getFirst().tried()).isFalse();
    var both = offered(properties -> {
      properties.setProviders(List.of("openai"));
      properties.setOpenaiModel("gpt-6-sol");
    });
    assertThat(both).extracting(AiOffer.Provider::model).containsExactly("gpt-6-sol");
    assertThat(offered(properties -> {
      properties.setProviders(List.of("openai"));
      properties.setOpenaiModel("bad/model");
    })).as("a wrong model is never swapped for another").isEmpty();
  }

  /** ADR-0042 §3: only OpenAI and Gemini, which had their model settings before the list, are on without being named. */
  @Test
  void anthropicIsOfferedOnlyWhenTheOperatorNamesIt() {
    assertThat(offered(properties -> properties.setAnthropicModel("claude-haiku-5-5"))).isEmpty();
    var named = offered(properties -> properties.setProviders(List.of("gemini", "anthropic", "openai")));
    assertThat(named).extracting(AiOffer.Provider::id).containsExactly("openai", "anthropic", "gemini");
    assertThat(named.get(1)).extracting(AiOffer.Provider::name, AiOffer.Provider::model, AiOffer.Provider::tried)
      .containsExactly("Anthropic Claude", "claude-haiku-5-5", false);
    assertThat(offered(properties -> {
      properties.setProviders(List.of("anthropic"));
      properties.setAnthropicModel("claude-sonnet-5-6");
    })).extracting(AiOffer.Provider::model).containsExactly("claude-sonnet-5-6");
    assertThat(offered(properties -> {
      properties.setProviders(List.of("anthropic"));
      properties.setAnthropicModel("bad/model");
    })).isEmpty();
  }

  @Test
  void anUnknownNameIsIgnoredWithOneLogLineThatDoesNotRepeatIt(CapturedOutput output) {
    assertThat(offered(properties -> properties.setProviders(List.of("gemini", "not-a-provider"))))
      .extracting(AiOffer.Provider::id).containsExactly("gemini");
    assertThat(output).contains("KEYNEST_AI_PROVIDERS holds 1 name(s)").doesNotContain("not-a-provider");
  }

  @Test
  void everyReviewedProviderHasACompleteDataNotice() {
    for (var entry : List.of(OpenAiProvider.ENTRY, AnthropicProvider.ENTRY, GeminiProvider.ENTRY)) {
      var notice = entry.notice();
      assertThat(AiTransport.validModel(entry.suggestedModel())).isTrue();
      assertThat(entry.name()).hasSizeBetween(1, 40);
      assertThat(List.of(notice.company(), notice.training(), notice.keeps(), notice.place()))
        .allSatisfy(text -> assertThat(text).isNotBlank().hasSizeLessThanOrEqualTo(200));
      assertThat(URI.create(notice.terms()).getScheme()).isEqualTo("https");
      assertThat(LocalDate.parse(notice.checkedOn())).isAfterOrEqualTo(LocalDate.of(2026, 12, 31));
    }
  }
}
