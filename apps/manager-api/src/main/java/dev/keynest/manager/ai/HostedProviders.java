package dev.keynest.manager.ai;

import dev.keynest.manager.config.AiOffer;
import dev.keynest.manager.config.AiProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.net.URI;
import java.util.Map;
import java.util.Set;

/**
 * ADR-0042 §3: the reviewed providers that share an adapter, one entry each. An address, a request field or a data
 * notice changes only here, with review, and never through a setting. Each was written from the provider's own pages,
 * read on the date its notice gives, and none has answered Keynest with a real key.
 */
@Configuration
public class HostedProviders {
  private static final String CHECKED = "2026-12-31";
  private static final String CHECKED_LATER = "2027-01-01";
  private static final Map<String, Object> LOW = Map.of("reasoning_effort", "low");
  private static final Map<String, Object> NONE = Map.of("reasoning_effort", "none");
  private static final Map<String, Object> TOGETHER_OFF = Map.of("reasoning", Map.of("enabled", false));

  /** Every K3 model always thinks; {@code low} is the least this one takes. */
  static final ChatProvider.Entry KIMI = new ChatProvider.Entry(
    new AiProviderEntry("kimi", "Kimi", "kimi-k3.2-flash", null, new AiOffer.Notice("Moonshot AI",
      "Its terms let it use what you send to improve its services, which can include training its models, unless your "
        + "account has a written agreement that says otherwise.",
      "Its pages give no fixed time.", "Its pages don’t say. Its terms follow the law of Singapore.",
      "https://platform.kimi.ai/docs/agreement/modeluse", CHECKED)),
    URI.create("https://api.moonshot.ai/v1/chat/completions"), URI.create("https://api.moonshot.ai/v1/models"),
    "max_completion_tokens", Map.of(),
    Map.of("kimi-k3.2-flash", new ChatProvider.Thinking(LOW, true), "kimi-k3", new ChatProvider.Thinking(LOW, true),
      "kimi-k3.1-pro", new ChatProvider.Thinking(LOW, true), "kimi-k3.1-pro-highspeed",
      new ChatProvider.Thinking(LOW, true)),
    Set.of());

  static final ChatProvider.Entry MISTRAL = new ChatProvider.Entry(
    new AiProviderEntry("mistral", "Mistral", "mistral-small-2603", null,
      new AiOffer.Notice("Mistral AI",
        "It may train its models on what you send, on the free plan and on paid ones, unless you opt out in your "
          + "account’s settings.",
        "30 days, to check for misuse.", "The European Union, though some features may pass data on to other places.",
        "https://legal.mistral.ai/terms/privacy-policy/", CHECKED)),
    URI.create("https://api.mistral.ai/v1/chat/completions"), URI.create("https://api.mistral.ai/v1/models"),
    "max_tokens", Map.of(), Map.of("mistral-small-2603", new ChatProvider.Thinking(NONE, false), "mistral-medium-3-5",
      new ChatProvider.Thinking(NONE, false)),
    Set.of());

  /** The gpt-oss models always think; the reasoning is left out of the answer. */
  static final ChatProvider.Entry GROQ = new ChatProvider.Entry(
    new AiProviderEntry("groq", "Groq", "openai/gpt-oss-20b", null,
      new AiOffer.Notice("Groq", "Its agreement doesn’t let it train models on it, unless you allow that.",
        "Not kept, except for up to 30 days where Groq looks into a failure or misuse.",
        "What it keeps is stored in the United States.", "https://console.groq.com/docs/your-data", CHECKED)),
    URI.create("https://api.groq.com/openai/v1/chat/completions"), URI.create("https://api.groq.com/openai/v1/models"),
    "max_completion_tokens", Map.of(),
    Map.of("openai/gpt-oss-20b",
      new ChatProvider.Thinking(Map.of("reasoning_effort", "low", "include_reasoning", false), true),
      "openai/gpt-oss-120b",
      new ChatProvider.Thinking(Map.of("reasoning_effort", "low", "include_reasoning", false), true)),
    Set.of());

  /**
   * One address in front of many companies. Every request asks for companies that keep nothing as a routine, don't
   * collect the text and support every field sent, so a schema is never dropped silently. {@code max_tokens} is the older
   * of two names for the same limit, kept because the model's own page lists it, and a field that a company doesn't list
   * would rule that company out.
   */
  static final ChatProvider.Entry OPENROUTER = new ChatProvider.Entry(
    new AiProviderEntry("openrouter", "OpenRouter", "openai/gpt-oss-20b", null, new AiOffer.Notice("OpenRouter",
      "OpenRouter doesn’t train on it, unless your account has opted in. It passes it to another company that runs the model, and Keynest asks for one "
        + "that doesn’t collect it.",
      "Not kept as a routine, unless your account has logging on. OpenRouter or that company may keep some to look into misuse, or where the law calls "
        + "for it.",
      "OpenRouter’s servers are in the United States. The company that runs the model may be anywhere.",
      "https://openrouter.ai/privacy", CHECKED)),
    URI.create("https://openrouter.ai/api/v1/chat/completions"), URI.create("https://openrouter.ai/api/v1/key"),
    "max_tokens", Map.of("provider", Map.of("zdr", true, "data_collection", "deny", "require_parameters", true)),
    Map.of("openai/gpt-oss-20b",
      new ChatProvider.Thinking(Map.of("reasoning", Map.of("effort", "low", "exclude", true)), true),
      "openai/gpt-oss-120b",
      new ChatProvider.Thinking(Map.of("reasoning", Map.of("effort", "low", "exclude", true)), true)),
    Set.of());

  /** Its Chat API takes no schema, so it uses the Responses shape, without the fields its page doesn't document. */
  static final OpenAiProvider.Shape DEEPSEEK = new OpenAiProvider.Shape(
    new AiProviderEntry("deepseek", "DeepSeek", "deepseek-flash", null,
      new AiOffer.Notice("DeepSeek",
        "Its privacy policy lets it train its models on what you send, unless you write to DeepSeek to opt out.",
        "For as long as the account exists, and longer in some cases.", "China.",
        "https://cdn.deepseek.com/policies/en-US/deepseek-privacy-policy.html", CHECKED)),
    URI.create("https://api.deepseek.com/responses"), "/models", Set.of(), Set.of("deepseek-flash", "deepseek-v4-pro"));

  /**
   * Grok. Its ID is the company's former name and not {@code grok}, which one wrong letter would turn into Groq, another
   * company. Its Responses shape is the one its pages describe a schema for. Only {@code grok-4.3} can answer without
   * thinking; the others refuse that setting.
   */
  static final OpenAiProvider.Shape XAI = new OpenAiProvider.Shape(
    new AiProviderEntry("xai", "Grok", "grok-4.3", null,
      new AiOffer.Notice("SpaceXSI, formerly xAI",
        "It doesn’t train its models on it, unless the account has allowed that.",
        "30 days, for auditing, or longer where the law or a suspected misuse calls for it.",
        "Its pages promise no region for the address Keynest uses.",
        "https://spacexsi.com/legal/terms-of-service-enterprise", CHECKED_LATER)),
    URI.create("https://api.grok.com/v1/responses"), "/v1/models", Set.of(OpenAiProvider.Way.STORE,
      OpenAiProvider.Way.STRICT, OpenAiProvider.Way.NULL_AS_ANY_OF, OpenAiProvider.Way.WRONG_KEY_IS_400),
    Set.of("grok-4.3"));

  /** Its page asks for the schema in the instructions as well as in its field. */
  static final ChatProvider.Entry TOGETHER = new ChatProvider.Entry(
    new AiProviderEntry("together", "Together AI", "zai-org/GLM-5.2", null,
      new AiOffer.Notice("Together AI",
        "It doesn’t train models or improve its products with it, unless the key’s organization has allowed that.",
        "Not kept, unless the key’s organization has turned on prompt storage. Data computed from it may stay in "
          + "memory or on disk for up to 24 hours.",
        "Its pages name no fixed place for the address Keynest uses.",
        "https://docs.together.ai/docs/zero-data-retention", CHECKED_LATER)),
    URI.create("https://api.together.ai/v1/chat/completions"), URI.create("https://api.together.ai/v1/models"),
    "max_tokens", Map.of(), Map.of("zai-org/GLM-5.2", new ChatProvider.Thinking(TOGETHER_OFF, false), "Qwen/Qwen3.5-9B",
      new ChatProvider.Thinking(TOGETHER_OFF, false)),
    Set.of(ChatProvider.Way.SCHEMA_IN_WORDS, ChatProvider.Way.EOS));

  /**
   * Its page says that a schema turns the reasoning off, and doesn't say whether this model takes {@code none}, which
   * other models there refuse. So it is asked for {@code low}, with room in case it thinks.
   */
  static final ChatProvider.Entry FIREWORKS = new ChatProvider.Entry(
    new AiProviderEntry("fireworks", "Fireworks AI", "accounts/fireworks/models/deepseek-v4p1-flash", null,
      new AiOffer.Notice("Fireworks AI", "It doesn’t train its models on it, unless the account has allowed that.",
        "Not kept for open models, unless the account has allowed that. A cache that serves only the key’s account is "
          + "deleted within 24 hours.",
        "The United States, Germany, Iceland, Japan, Malaysia, Singapore or the United Kingdom.",
        "https://fireworks.ai/security", CHECKED_LATER)),
    URI.create("https://api.fireworks.ai/inference/v1/chat/completions"),
    URI.create("https://api.fireworks.ai/v1/accounts/fireworks/models"), "max_tokens", Map.of(),
    Map.of("accounts/fireworks/models/deepseek-v4p1-flash", new ChatProvider.Thinking(LOW, true)),
    Set.of(ChatProvider.Way.SCHEMA_IN_WORDS, ChatProvider.Way.NO_STRICT, ChatProvider.Way.NULL_AS_ANY_OF));

  /** The gpt-oss model always thinks; the reasoning is left out of the answer. */
  static final ChatProvider.Entry CEREBRAS = new ChatProvider.Entry(
    new AiProviderEntry("cerebras", "Cerebras", "gpt-oss-120b", null,
      new AiOffer.Notice("Cerebras", "Its terms don’t let it train models on it.",
        "Not kept, apart from a cache in memory for up to an hour that serves only the key’s organization.",
        "The United States and other countries.", "https://www.cerebras.ai/terms-of-service", CHECKED_LATER)),
    URI.create("https://api.cerebras.ai/v1/chat/completions"), URI.create("https://api.cerebras.ai/v1/models"),
    "max_completion_tokens", Map.of(),
    Map.of("gpt-oss-120b",
      new ChatProvider.Thinking(Map.of("reasoning_effort", "low", "reasoning_format", "hidden"), true), "qwen-3.8-27b",
      new ChatProvider.Thinking(NONE, false)),
    Set.of(ChatProvider.Way.NULL_AS_ANY_OF));

  /** It takes no schema, so the instructions carry it and Keynest's own checks are the only ones. */
  static final ChatProvider.Entry ZAI = new ChatProvider.Entry(
    new AiProviderEntry("zai", "Z.ai", "glm-5.3-flash", null, new AiOffer.Notice("Jingsheng Hengxing Technology (Z.ai)",
      "Its terms let it use the text to run and improve its services, but not to train models, except where needed to "
        + "prevent abuse, for safety or to act on feedback.",
      "Only as long as needed to provide the service, prevent misuse or follow the law. Its terms give no fixed time.",
      "Generally Singapore.", "https://docs.z.ai/legal-agreement/privacy-policy", CHECKED_LATER)),
    URI.create("https://api.z.ai/api/paas/v4/chat/completions"), null, "max_tokens", Map.of(),
    Map.of("glm-5.3-flash", new ChatProvider.Thinking(LOW, true), "glm-5.3", new ChatProvider.Thinking(LOW, true),
      "glm-5.4", new ChatProvider.Thinking(LOW, true)),
    Set.of(ChatProvider.Way.JSON_ONLY));

  @Bean
  AiProvider kimiAiProvider(AiProperties properties) {
    return new ChatProvider(KIMI, properties);
  }

  @Bean
  AiProvider deepseekAiProvider(AiProperties properties) {
    return new OpenAiProvider(DEEPSEEK, properties);
  }

  @Bean
  AiProvider mistralAiProvider(AiProperties properties) {
    return new ChatProvider(MISTRAL, properties);
  }

  @Bean
  AiProvider groqAiProvider(AiProperties properties) {
    return new ChatProvider(GROQ, properties);
  }

  @Bean
  AiProvider openrouterAiProvider(AiProperties properties) {
    return new ChatProvider(OPENROUTER, properties);
  }

  @Bean
  AiProvider xaiAiProvider(AiProperties properties) {
    return new OpenAiProvider(XAI, properties);
  }

  @Bean
  AiProvider togetherAiProvider(AiProperties properties) {
    return new ChatProvider(TOGETHER, properties);
  }

  @Bean
  AiProvider fireworksAiProvider(AiProperties properties) {
    return new ChatProvider(FIREWORKS, properties);
  }

  @Bean
  AiProvider cerebrasAiProvider(AiProperties properties) {
    return new ChatProvider(CEREBRAS, properties);
  }

  @Bean
  AiProvider zaiAiProvider(AiProperties properties) {
    return new ChatProvider(ZAI, properties);
  }
}
