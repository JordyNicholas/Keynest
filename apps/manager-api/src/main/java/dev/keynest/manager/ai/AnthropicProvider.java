package dev.keynest.manager.ai;

import com.fasterxml.jackson.databind.JsonNode;
import dev.keynest.manager.config.AiOffer;
import dev.keynest.manager.config.AiProperties;
import dev.keynest.manager.policy.StatedRules;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * ADR-0042 §7: Anthropic's Messages API behind the same port as the others. One fixed address, the owner's key in
 * {@code x-api-key}, the same transport bounds and the same strict JSON answers. Nothing is kept between calls: no
 * tools, no files, no cached prompt, no earlier turns.
 */
@Component
public final class AnthropicProvider implements AiProvider, AutoCloseable {
  private static final URI ENDPOINT = URI.create("https://api.anthropic.com/v1/messages");
  private static final String VERSION = "2026-10-21";
  static final AiProviderEntry ENTRY = new AiProviderEntry("anthropic", "Anthropic Claude", "claude-haiku-5-5", null,
    new AiOffer.Notice("Anthropic", "Anthropic’s commercial terms say that it may not train its models on it.",
      "Up to 30 days, or longer where the law calls for it. Text flagged as misuse is kept for up to 2 years.",
      "Stored in the United States. The model may run in any region, unless the key’s workspace is limited to the US.",
      "https://www.anthropic.com/legal/commercial-terms", "2026-12-31"));
  /**
   * Models whose thinking can be turned off, from Anthropic's page on that, read on December 31, 2026. Thinking counts
   * against the output tokens, so with it off 512 are enough. Any other model gets no setting, because one it doesn't
   * take is refused, and more room instead (ADR-0042 §7).
   */
  private static final Set<String> THINKING_OFF = Set.of("claude-haiku-5-5", "claude-opus-5");
  private static final Set<String> THINKING_BLOCKS = Set.of("thinking", "redacted_thinking");
  private final AiTransport transport;
  private final URI endpoint;
  private final String model;

  @Autowired
  public AnthropicProvider(AiProperties properties) {
    this(ENDPOINT, Duration.ofSeconds(15), ENTRY.modelIfNamed(properties, properties.getAnthropicModel()));
  }

  // Package-private seam for loopback mock-server tests; never exposed as configuration.
  AnthropicProvider(URI endpoint, Duration timeout, String model) {
    if (!AiTransport.allowedDestination(endpoint, ENDPOINT, "/v1/messages")) {
      throw new IllegalArgumentException("unsupported AI transport destination");
    }
    this.transport = new AiTransport(timeout);
    this.endpoint = endpoint;
    this.model = model;
  }

  @Override
  public String id() {
    return ENTRY.id();
  }

  @Override
  public String name() {
    return ENTRY.name();
  }

  @Override
  public boolean configured() {
    return AiTransport.validModel(model);
  }

  @Override
  public String model() {
    return model;
  }

  @Override
  public boolean tried() {
    return ENTRY.tried(model);
  }

  @Override
  public AiOffer.Notice notice() {
    return ENTRY.notice();
  }

  @Override
  public String explain(PolicyFacts facts, ProviderCredential credential) {
    return AiExplanation.read(
      call(OpenAiProvider.EXPLAIN_INSTRUCTIONS, AiExplanation.input(facts), AiExplanation.schema(), credential),
      credential);
  }

  @Override
  public StatedRules suggestRules(String ruleText, ProviderCredential credential) {
    String input = "<<<KEYNEST_DATA\n" + ruleText + "\nKEYNEST_DATA>>>";
    return RulesFields.read(call(OpenAiProvider.RULES_INSTRUCTIONS, input, RulesFields.schema(), credential),
      credential);
  }

  @Override
  public StatedRules readRulesError(String error, ProviderCredential credential) {
    return RulesFields.read(
      call(RulesFields.ERROR_INSTRUCTIONS, RulesFields.input(error), RulesFields.schema(), credential), credential);
  }

  @Override
  public BreachFields readBreachNotice(String cleaned, ProviderCredential credential) {
    return BreachFields.read(
      call(BreachFields.INSTRUCTIONS, BreachFields.input(cleaned), BreachFields.schema(), credential), credential);
  }

  private JsonNode call(String instructions, String input, Map<String, Object> schema, ProviderCredential credential) {
    if (!configured())
      throw new AiFailure(AiFailure.Code.AI_UNAVAILABLE);
    boolean thinkingOff = THINKING_OFF.contains(model);
    var body = new LinkedHashMap<String, Object>();
    body.put("model", model);
    body.put("max_tokens", thinkingOff ? AiTransport.OUTPUT_TOKENS : AiTransport.OUTPUT_TOKENS_WITH_THINKING);
    body.put("stream", false);
    if (thinkingOff)
      body.put("thinking", Map.of("type", "disabled"));
    body.put("system", instructions);
    body.put("messages", List.of(Map.of("role", "user", "content", input)));
    body.put("output_config", Map.of("format", Map.of("type", "json_schema", "schema", schema)));
    byte[] request;
    try {
      request = AiJson.MAPPER.writeValueAsBytes(body);
    } catch (Exception ignored) {
      throw new AiFailure(AiFailure.Code.AI_UNAVAILABLE);
    }
    return transport.post(endpoint, headers(credential), request, answer -> read(answer, credential));
  }

  private static Map<String, String> headers(ProviderCredential credential) {
    return Map.of("x-api-key", credential.transportValue(), "anthropic-version", VERSION);
  }

  /** Only a 401 says that the key itself is wrong; a 403 may be about what it may read (ADR-0041 §4). */
  @Override
  public KeyCheck check(ProviderCredential credential) {
    if (!configured())
      return KeyCheck.UNKNOWN;
    try {
      return AiTransport
        .keyCheck(transport.status(AiTransport.sibling(endpoint, "/v1/models/" + model), headers(credential)));
    } catch (AiFailure unsettled) {
      return KeyCheck.UNKNOWN;
    }
  }

  /**
   * Only a finished answer counts: {@code stop_reason} {@code end_turn} and one text block, after any thinking blocks,
   * which are passed over unread. A refusal, a cut-off answer, one that missed the schema or a tool call is refused.
   */
  private static JsonNode read(AiTransport.Answer answer, ProviderCredential credential) {
    if (answer.status() == 401 || answer.status() == 403)
      throw new AiFailure(AiFailure.Code.AI_PROVIDER_AUTH_FAILED);
    // A limit of the key's account; its monthly limit answers this too, until it ends.
    if (answer.status() == 429)
      throw new AiFailure(AiFailure.Code.AI_RATE_LIMITED);
    if (answer.status() != 200)
      throw new AiFailure(AiFailure.Code.AI_UNAVAILABLE);
    if (answer.compressed() || credential.appearsIn(answer.text()))
      throw new AiFailure(AiFailure.Code.AI_INVALID_OUTPUT);
    var root = AiJson.read(answer.body(), AiFailure.Code.AI_INVALID_OUTPUT);
    var content = root.path("content");
    if (!"message".equals(root.path("type").asText()) || !"assistant".equals(root.path("role").asText())
      || !"end_turn".equals(root.path("stop_reason").asText()) || !content.isArray() || content.isEmpty())
      throw new AiFailure(AiFailure.Code.AI_INVALID_OUTPUT);
    for (int i = 0; i < content.size() - 1; i++) {
      if (!THINKING_BLOCKS.contains(content.get(i).path("type").asText()))
        throw new AiFailure(AiFailure.Code.AI_INVALID_OUTPUT);
    }
    var last = content.get(content.size() - 1);
    if (!"text".equals(last.path("type").asText()) || !last.path("text").isTextual())
      throw new AiFailure(AiFailure.Code.AI_INVALID_OUTPUT);
    var result = AiJson.read(last.get("text").textValue().getBytes(StandardCharsets.UTF_8),
      AiFailure.Code.AI_INVALID_OUTPUT);
    if (!result.isObject())
      throw new AiFailure(AiFailure.Code.AI_INVALID_OUTPUT);
    return result;
  }

  @Override
  public void close() {
    transport.close();
  }
}
