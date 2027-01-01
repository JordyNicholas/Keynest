package dev.keynest.manager.ai;

import static org.assertj.core.api.Assertions.assertThat;

import dev.keynest.manager.config.AiOffer;
import dev.keynest.manager.config.AiProperties;
import java.net.URI;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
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
    var hosted = new HostedProviders();
    try (var openai = new OpenAiProvider(properties);
      var anthropic = new AnthropicProvider(properties);
      var gemini = new GeminiProvider(properties)) {
      return new AiCatalog(properties,
        List.of(gemini, openai, anthropic, hosted.kimiAiProvider(properties), hosted.deepseekAiProvider(properties),
          hosted.mistralAiProvider(properties), hosted.groqAiProvider(properties),
          hosted.openrouterAiProvider(properties), hosted.xaiAiProvider(properties),
          hosted.togetherAiProvider(properties), hosted.fireworksAiProvider(properties),
          hosted.cerebrasAiProvider(properties), hosted.zaiAiProvider(properties)))
        .providers();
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

  /** ADR-0042 §3: the providers that share an adapter, each off until named, with its own model setting. */
  @Test
  void theHostedProvidersAreOfferedOnlyWhenNamedAndTakeTheirOwnModel() {
    assertThat(offered(properties -> properties.setModels(Map.of("groq", "openai/gpt-oss-120b")))).isEmpty();
    var all = offered(properties -> {
      properties.setProviders(List.of("zai", "cerebras", "fireworks", "together", "xai", "deepseek", "kimi",
        "openrouter", "groq", "mistral", "gemini", "anthropic", "openai"));
      properties.setModels(Map.of("groq", "openai/gpt-oss-120b", "kimi", ""));
    });
    assertThat(all).extracting(AiOffer.Provider::id).containsExactly("openai", "anthropic", "gemini", "mistral", "groq",
      "openrouter", "kimi", "deepseek", "xai", "together", "fireworks", "cerebras", "zai");
    assertThat(all).extracting(AiOffer.Provider::model).containsExactly("gpt-6-luna", "claude-haiku-5-5",
      "gemini-3.5-flash-lite", "mistral-small-2603", "openai/gpt-oss-120b", "openai/gpt-oss-20b", "kimi-k3.2-flash",
      "deepseek-flash", "grok-4.3", "zai-org/GLM-5.2", "accounts/fireworks/models/deepseek-v4p1-flash", "gpt-oss-120b",
      "glm-5.3-flash");
    assertThat(all).filteredOn(AiOffer.Provider::tried).extracting(AiOffer.Provider::id).containsExactly("gemini");
    assertThat(offered(properties -> {
      properties.setProviders(List.of("mistral"));
      properties.setModels(Map.of("mistral", "bad model"));
    })).as("a wrong model is never swapped for another").isEmpty();
  }

  @Test
  void anUnknownNameIsIgnoredWithOneLogLineThatDoesNotRepeatIt(CapturedOutput output) {
    assertThat(offered(properties -> properties.setProviders(List.of("gemini", "not-a-provider"))))
      .extracting(AiOffer.Provider::id).containsExactly("gemini");
    assertThat(output).contains("KEYNEST_AI_PROVIDERS holds 1 name(s)").doesNotContain("not-a-provider");
  }

  @Test
  void everyReviewedProviderHasACompleteDataNotice() {
    for (var entry : List.of(OpenAiProvider.ENTRY, AnthropicProvider.ENTRY, GeminiProvider.ENTRY,
      HostedProviders.KIMI.about(), HostedProviders.DEEPSEEK.about(), HostedProviders.MISTRAL.about(),
      HostedProviders.GROQ.about(), HostedProviders.OPENROUTER.about(), HostedProviders.XAI.about(),
      HostedProviders.TOGETHER.about(), HostedProviders.FIREWORKS.about(), HostedProviders.CEREBRAS.about(),
      HostedProviders.ZAI.about())) {
      var notice = entry.notice();
      assertThat(AiTransport.validBodyModel(entry.suggestedModel())).isTrue();
      assertThat(entry.name()).hasSizeBetween(1, 40);
      assertThat(List.of(notice.company(), notice.training(), notice.keeps(), notice.place()))
        .allSatisfy(text -> assertThat(text).isNotBlank().hasSizeLessThanOrEqualTo(200));
      assertThat(URI.create(notice.terms()).getScheme()).isEqualTo("https");
      assertThat(LocalDate.parse(notice.checkedOn())).isAfterOrEqualTo(LocalDate.of(2026, 12, 31));
    }
  }
}
