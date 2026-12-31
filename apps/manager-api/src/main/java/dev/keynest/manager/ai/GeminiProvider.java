package dev.keynest.manager.ai;

import com.fasterxml.jackson.databind.JsonNode;
import dev.keynest.manager.config.AiOffer;
import dev.keynest.manager.config.AiProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * ADR-0040: Google Gemini behind the same port as OpenAI. One fixed address with only the operator's reviewed model
 * name in it, the owner's key in {@code x-goog-api-key} and never in the address, the same transport bounds, and the
 * same strict one-field JSON answers. Nothing is kept between calls: no tools, no cached content, no files, no earlier
 * turns.
 */
@Component
public final class GeminiProvider implements AiProvider, AutoCloseable {
  private static final String BASE = "https://generativelanguage.googleapis.com/v1beta/models/";
  private static final String METHOD = ":generateContent";
  private static final Set<String> PART_FIELDS = Set.of("text", "thoughtSignature", "thought");
  private static final Pattern LIGHT_GEMINI_3 = Pattern.compile("gemini-3(?:\\.[56])?-flash(?:-preview)?(?:-\\d+)?");
  static final AiProviderEntry ENTRY = new AiProviderEntry("gemini", "Google Gemini", "gemini-3.5-flash-lite",
    "gemini-3.5-flash-lite",
    new AiOffer.Notice("Google",
      "On the free tier, Google may use it to improve its products and people may review it. On the paid tier, it "
        + "doesn’t.",
      "55 days, to check for misuse. The free tier’s terms set no limit for other uses.",
      "Any country where Google or its agents have facilities.", "https://ai.google.dev/gemini-api/terms",
      "2026-12-31"));
  private final AiTransport transport;
  private final URI endpoint;
  private final String model;

  @Autowired
  public GeminiProvider(AiProperties properties) {
    this(null, Duration.ofSeconds(15), ENTRY.model(properties, properties.getGeminiModel()));
  }

  // Package-private seam for loopback mock-server tests; never exposed as configuration.
  GeminiProvider(URI testEndpoint, Duration timeout, String model) {
    this.model = model;
    URI fixed = AiTransport.validModel(model) ? URI.create(BASE + model + METHOD) : null;
    URI chosen = testEndpoint == null ? fixed : testEndpoint;
    if (chosen != null && !(chosen.equals(fixed)
      || fixed != null && AiTransport.allowedDestination(chosen, fixed, "/v1beta/models/" + model + METHOD))) {
      throw new IllegalArgumentException("unsupported AI transport destination");
    }
    this.transport = new AiTransport(timeout);
    this.endpoint = chosen;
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
    return endpoint != null;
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
    var schema = Map.of("type", "object", "properties", Map.of("explanation", Map.of("type", "string")), "required",
      List.of("explanation"), "additionalProperties", false);
    String input;
    try {
      input = AiJson.MAPPER.writeValueAsString(facts);
    } catch (Exception ignored) {
      throw new AiFailure(AiFailure.Code.AI_UNAVAILABLE);
    }
    var result = call(OpenAiProvider.EXPLAIN_INSTRUCTIONS, input, schema, credential);
    if (result.size() != 1 || !result.path("explanation").isTextual())
      throw new AiFailure(AiFailure.Code.AI_INVALID_OUTPUT);
    String text = result.get("explanation").textValue();
    if (text.isBlank() || text.length() > 4000 || credential.appearsIn(text))
      throw new AiFailure(AiFailure.Code.AI_INVALID_OUTPUT);
    return text;
  }

  @Override
  public RulesFields suggestRules(String ruleText, ProviderCredential credential) {
    String input = "<<<KEYNEST_DATA\n" + ruleText + "\nKEYNEST_DATA>>>";
    return RulesFields.read(call(OpenAiProvider.RULES_INSTRUCTIONS, input, RulesFields.schema(), credential),
      credential);
  }

  /**
   * ADR-0040 §1: the least thinking the model family allows, because thinking counts against the output tokens. The
   * table follows Google's thinking guide for the models listed in December 2026; a model it doesn't know, or an image
   * model, gets no setting, the model's default and more output tokens (ADR-0042 §7). A wrong setting fails closed:
   * Google answers 400, so {@code AI_UNAVAILABLE}, and the guide recommends a Flash or Flash-Lite model.
   */
  static Map<String, Object> thinking(String model) {
    String name = model.toLowerCase(Locale.ROOT);
    if (name.startsWith("gemini-2.5") && name.contains("image"))
      return null;
    if (name.startsWith("gemini-2.5-pro"))
      return Map.of("thinkingBudget", 128);
    if (name.startsWith("gemini-2.5-flash"))
      return Map.of("thinkingBudget", 0);
    if (name.startsWith("gemini-3")) {
      boolean minimal = name.contains("flash-lite") && !name.contains("image")
        || LIGHT_GEMINI_3.matcher(name).matches();
      return Map.of("thinkingLevel", minimal ? "minimal" : "low");
    }
    return null;
  }

  private JsonNode call(String instructions, String input, Map<String, Object> schema, ProviderCredential credential) {
    if (!configured())
      throw new AiFailure(AiFailure.Code.AI_UNAVAILABLE);
    var generation = new LinkedHashMap<String, Object>();
    generation.put("responseMimeType", "application/json");
    generation.put("responseJsonSchema", schema);
    var thinking = thinking(model);
    generation.put("maxOutputTokens",
      thinking == null ? AiTransport.OUTPUT_TOKENS_WITH_THINKING : AiTransport.OUTPUT_TOKENS);
    generation.put("candidateCount", 1);
    if (thinking != null)
      generation.put("thinkingConfig", thinking);
    var body = new LinkedHashMap<String, Object>();
    body.put("systemInstruction", Map.of("parts", List.of(Map.of("text", instructions))));
    body.put("contents", List.of(Map.of("role", "user", "parts", List.of(Map.of("text", input)))));
    body.put("generationConfig", generation);
    byte[] request;
    try {
      request = AiJson.MAPPER.writeValueAsBytes(body);
    } catch (Exception ignored) {
      throw new AiFailure(AiFailure.Code.AI_UNAVAILABLE);
    }
    return transport.post(endpoint, Map.of("x-goog-api-key", credential.transportValue()), request,
      answer -> read(answer, credential));
  }

  @Override
  public KeyCheck check(ProviderCredential credential) {
    if (!configured())
      return KeyCheck.UNKNOWN;
    try {
      return transport.get(AiTransport.sibling(endpoint, "/v1beta/models/" + model),
        Map.of("x-goog-api-key", credential.transportValue()), GeminiProvider::checked);
    } catch (AiFailure unsettled) {
      return KeyCheck.UNKNOWN;
    }
  }

  private static KeyCheck checked(AiTransport.Answer answer) {
    int status = answer.status();
    if (status == 401 || status == 403 || status == 400 && invalidKey(answer))
      return KeyCheck.REFUSED;
    return status == 200 ? KeyCheck.ACCEPTED : KeyCheck.UNKNOWN;
  }

  static JsonNode read(AiTransport.Answer answer, ProviderCredential credential) {
    int status = answer.status();
    if (status == 401 || status == 403 || status == 400 && invalidKey(answer))
      throw new AiFailure(AiFailure.Code.AI_PROVIDER_AUTH_FAILED);
    if (status == 429)
      throw new AiFailure(AiFailure.Code.AI_RATE_LIMITED);
    if (status != 200)
      throw new AiFailure(AiFailure.Code.AI_UNAVAILABLE);
    if (answer.compressed() || credential.appearsIn(answer.text()))
      throw new AiFailure(AiFailure.Code.AI_INVALID_OUTPUT);
    var root = AiJson.read(answer.body(), AiFailure.Code.AI_INVALID_OUTPUT);
    var candidates = root.path("candidates");
    if (!root.isObject() || root.path("promptFeedback").has("blockReason") || !candidates.isArray()
      || candidates.size() != 1)
      throw new AiFailure(AiFailure.Code.AI_INVALID_OUTPUT);
    var candidate = candidates.get(0);
    var content = candidate.path("content");
    var parts = content.path("parts");
    if (!"STOP".equals(candidate.path("finishReason").asText()) || !"model".equals(content.path("role").asText())
      || !parts.isArray() || parts.size() != 1)
      throw new AiFailure(AiFailure.Code.AI_INVALID_OUTPUT);
    var part = parts.get(0);
    if (!part.isObject() || !part.path("text").isTextual() || part.path("thought").asBoolean(false)
      || part.has("thought") && !part.get("thought").isBoolean())
      throw new AiFailure(AiFailure.Code.AI_INVALID_OUTPUT);
    var names = part.fieldNames();
    while (names.hasNext()) {
      if (!PART_FIELDS.contains(names.next()))
        throw new AiFailure(AiFailure.Code.AI_INVALID_OUTPUT);
    }
    var result = AiJson.read(part.get("text").textValue().getBytes(StandardCharsets.UTF_8),
      AiFailure.Code.AI_INVALID_OUTPUT);
    if (!result.isObject())
      throw new AiFailure(AiFailure.Code.AI_INVALID_OUTPUT);
    return result;
  }

  /** Only Google's machine-readable reason is read; the error's message text never is. */
  private static boolean invalidKey(AiTransport.Answer answer) {
    JsonNode root;
    try {
      root = AiJson.read(answer.body(), AiFailure.Code.AI_UNAVAILABLE);
    } catch (AiFailure unreadable) {
      return false;
    }
    for (JsonNode detail : root.path("error").path("details")) {
      if ("API_KEY_INVALID".equals(detail.path("reason").asText()))
        return true;
    }
    return false;
  }

  @Override
  public void close() {
    transport.close();
  }
}
