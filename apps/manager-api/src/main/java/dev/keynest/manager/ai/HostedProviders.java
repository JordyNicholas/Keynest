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
 * read on December 31, 2026, and none has answered Keynest with a real key.
 */
@Configuration
public class HostedProviders {
  private static final String CHECKED = "2026-12-31";
  private static final Map<String, Object> LOW = Map.of("reasoning_effort", "low");
  private static final Map<String, Object> NONE = Map.of("reasoning_effort", "none");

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
      new ChatProvider.Thinking(LOW, true)));

  static final ChatProvider.Entry MISTRAL = new ChatProvider.Entry(
    new AiProviderEntry("mistral", "Mistral", "mistral-small-2603", null,
      new AiOffer.Notice("Mistral AI",
        "It may train its models on what you send, on the free plan and on paid ones, unless you opt out in your "
          + "account’s settings.",
        "30 days, to check for misuse.", "The European Union, though some features may pass data on to other places.",
        "https://legal.mistral.ai/terms/privacy-policy/", CHECKED)),
    URI.create("https://api.mistral.ai/v1/chat/completions"), URI.create("https://api.mistral.ai/v1/models"),
    "max_tokens", Map.of(), Map.of("mistral-small-2603", new ChatProvider.Thinking(NONE, false), "mistral-medium-3-5",
      new ChatProvider.Thinking(NONE, false)));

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
      new ChatProvider.Thinking(Map.of("reasoning_effort", "low", "include_reasoning", false), true)));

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
      new ChatProvider.Thinking(Map.of("reasoning", Map.of("effort", "low", "exclude", true)), true)));

  /** Its Chat API takes no schema, so it uses the Responses shape, without the fields its page doesn't document. */
  static final OpenAiProvider.Shape DEEPSEEK = new OpenAiProvider.Shape(
    new AiProviderEntry("deepseek", "DeepSeek", "deepseek-flash", null,
      new AiOffer.Notice("DeepSeek",
        "Its privacy policy lets it train its models on what you send, unless you write to DeepSeek to opt out.",
        "For as long as the account exists, and longer in some cases.", "China.",
        "https://cdn.deepseek.com/policies/en-US/deepseek-privacy-policy.html", CHECKED)),
    URI.create("https://api.deepseek.com/responses"), "/models", false, Set.of("deepseek-flash", "deepseek-v4-pro"));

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
}
