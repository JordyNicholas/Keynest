package dev.keynest.manager.ai;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import dev.keynest.manager.config.AiOffer;
import dev.keynest.manager.config.AiProperties;

import dev.keynest.manager.policy.StatedRules;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * ADR-0042 §3 and §7: the one adapter for providers that copy the Chat Completions shape. What differs between them is
 * their reviewed {@link Entry}; everything else is the same for all: the owner's key in {@code Authorization}, the
 * transport's bounds, no tools, no streaming, no earlier turns and the same strict JSON answers. A field beside the
 * answer, such as a model's reasoning, is passed over unread.
 */
final class ChatProvider implements AiProvider, AutoCloseable {
  /**
   * One reviewed provider of this shape.
   *
   * @param endpoint   the exact address the text goes to
   * @param keyCheck   an address that needs the key, for the check before saving one (ADR-0041 §4); only its status is
   *                   read. Null when the provider documents none, and a key is then saved unchecked
   * @param tokenField the provider's name for the limit on output tokens
   * @param always     fields every request to this provider carries
   * @param models     the models whose page says how to turn thinking off or down, with those fields; any other model
   *                   gets no thinking setting and more room (ADR-0042 §7)
   * @param ways       where its page differs from the others'
   */
  record Entry(AiProviderEntry about, URI endpoint, URI keyCheck, String tokenField, Map<String, Object> always,
    Map<String, Thinking> models, Set<Way> ways) {
    Entry {
      always = Map.copyOf(always);
      models = Map.copyOf(models);
      ways = Set.copyOf(ways);
    }
  }

  /** What a provider's page asks for that the others' don't. Only {@link #EOS} changes what Keynest takes as an answer. */
  enum Way {
    /** It asks for the schema in the instructions as well. */
    SCHEMA_IN_WORDS,
    /** Its page documents no {@code strict}. */
    NO_STRICT,
    /** It takes no schema, only {@code json_object}, so the schema is in the instructions alone. */
    JSON_ONLY,
    /** It documents "a number or null" as {@code anyOf} and not as a list of types. */
    NULL_AS_ANY_OF,
    /** It may end a finished answer with {@code eos} instead of {@code stop}. */
    EOS
  }

  /** How a known model is asked to think least, and whether it then still thinks. */
  record Thinking(Map<String, Object> fields, boolean always) {
    Thinking {
      fields = Map.copyOf(fields);
    }
  }

  private final Entry entry;
  private final AiTransport transport;
  private final URI endpoint;
  private final String model;

  ChatProvider(Entry entry, AiProperties properties) {
    this(entry, entry.endpoint(), Duration.ofSeconds(15),
      entry.about().modelIfNamed(properties, properties.modelFor(entry.about().id())));
  }

  // Package-private seam for loopback mock-server tests; never exposed as configuration.
  ChatProvider(Entry entry, URI endpoint, Duration timeout, String model) {
    if (!AiTransport.allowedDestination(endpoint, entry.endpoint(), entry.endpoint().getPath())) {
      throw new IllegalArgumentException("unsupported AI transport destination");
    }
    this.entry = entry;
    this.transport = new AiTransport(timeout);
    this.endpoint = endpoint;
    this.model = model;
  }

  @Override
  public String id() {
    return entry.about().id();
  }

  @Override
  public String name() {
    return entry.about().name();
  }

  @Override
  public boolean configured() {
    // OpenRouter's ":online" searches the web with the text, outside the limits asked for (no tools, ADR-0042 §7).
    return AiTransport.validBodyModel(model) && !(model + ":").toLowerCase(java.util.Locale.ROOT).contains(":online:");
  }

  @Override
  public String model() {
    return model;
  }

  @Override
  public boolean tried() {
    return entry.about().tried(model);
  }

  @Override
  public AiOffer.Notice notice() {
    return entry.about().notice();
  }

  @Override
  public String explain(PolicyFacts facts, ProviderCredential credential) {
    return AiExplanation.read(call(OpenAiProvider.EXPLAIN_INSTRUCTIONS, AiExplanation.input(facts),
      "keynest_policy_explanation", AiExplanation.schema(), credential), credential);
  }

  @Override
  public StatedRules suggestRules(String ruleText, ProviderCredential credential) {
    return RulesFields.read(call(OpenAiProvider.RULES_INSTRUCTIONS, quoted(ruleText), "keynest_password_rules",
      RulesFields.schema(), credential), credential);
  }

  @Override
  public StatedRules readRulesError(String error, ProviderCredential credential) {
    return RulesFields.read(call(RulesFields.ERROR_INSTRUCTIONS, RulesFields.input(error), "keynest_password_rules",
      RulesFields.schema(), credential), credential);
  }

  @Override
  public BreachFields readBreachNotice(String cleaned, ProviderCredential credential) {
    return BreachFields.read(call(BreachFields.INSTRUCTIONS, BreachFields.input(cleaned), "keynest_breach_notice",
      BreachFields.schema(), credential), credential);
  }

  private JsonNode call(String instructions, String input, String schemaName, Map<String, Object> schema,
    ProviderCredential credential) {
    if (!configured())
      throw new AiFailure(AiFailure.Code.AI_UNAVAILABLE);
    var thinking = entry.models().get(model);
    byte[] request;
    try {
      request = AiJson.MAPPER.writeValueAsBytes(request(thinking, instructions, input, schemaName, schema));
    } catch (Exception ignored) {
      throw new AiFailure(AiFailure.Code.AI_UNAVAILABLE);
    }
    return transport.post(endpoint, authorization(credential), request,
      answer -> read(answer, credential, entry.ways().contains(Way.EOS) ? Set.of("stop", "eos") : Set.of("stop")));
  }

  private Map<String, Object> request(Thinking thinking, String instructions, String input, String schemaName,
    Map<String, Object> schema) throws JsonProcessingException {
    var ways = entry.ways();
    var sent = ways.contains(Way.NULL_AS_ANY_OF) ? nullsAsAnyOf(schema) : schema;
    boolean inWords = ways.contains(Way.SCHEMA_IN_WORDS) || ways.contains(Way.JSON_ONLY);
    var body = body(model, inWords ? withSchema(instructions, sent) : instructions, input, schemaName, sent);
    if (ways.contains(Way.JSON_ONLY))
      body.put("response_format", Map.of("type", "json_object"));
    else if (ways.contains(Way.NO_STRICT))
      body.put("response_format",
        Map.of("type", "json_schema", "json_schema", Map.of("name", schemaName, "schema", sent)));
    body.put(entry.tokenField(),
      thinking == null || thinking.always() ? AiTransport.OUTPUT_TOKENS_WITH_THINKING : AiTransport.OUTPUT_TOKENS);
    if (thinking != null)
      body.putAll(thinking.fields());
    body.putAll(entry.always());
    return body;
  }

  /** The instructions with the schema after them, for a server that may pass over {@code response_format}. */
  static String withSchema(String instructions, Map<String, Object> schema) throws JsonProcessingException {
    return instructions + "\nAnswer with one JSON object that fits this JSON Schema, and nothing else:\n"
      + AiJson.MAPPER.writeValueAsString(schema);
  }

  /** The same schema, with each property of several types written as {@code anyOf}. */
  static Map<String, Object> nullsAsAnyOf(Map<String, Object> schema) {
    var properties = new LinkedHashMap<String, Object>();
    ((Map<?, ?>) schema.get("properties")).forEach((name, property) -> {
      boolean several = property instanceof Map<?, ?> described && described.get("type") instanceof List<?>;
      properties.put((String) name,
        several
          ? Map.of("anyOf",
            ((List<?>) ((Map<?, ?>) property).get("type")).stream().map(type -> Map.of("type", type)).toList())
          : property);
    });
    var written = new LinkedHashMap<>(schema);
    written.put("properties", properties);
    return written;
  }

  /** The owner's pasted text as marked data; the caller refuses text that holds the mark. */
  static String quoted(String ruleText) {
    return "<<<KEYNEST_DATA\n" + ruleText + "\nKEYNEST_DATA>>>";
  }

  /** The fields every server of this shape gets: one question, a schema for the answer and no streaming. */
  static Map<String, Object> body(String model, String instructions, String input, String schemaName,
    Map<String, Object> schema) {
    var body = new LinkedHashMap<String, Object>();
    body.put("model", model);
    body.put("stream", false);
    body.put("messages",
      List.of(Map.of("role", "system", "content", instructions), Map.of("role", "user", "content", input)));
    body.put("response_format",
      Map.of("type", "json_schema", "json_schema", Map.of("name", schemaName, "strict", true, "schema", schema)));
    return body;
  }

  static Map<String, String> authorization(ProviderCredential credential) {
    return Map.of("Authorization", "Bearer " + credential.transportValue());
  }

  @Override
  public boolean checksKey() {
    return entry.keyCheck() != null;
  }

  @Override
  public KeyCheck check(ProviderCredential credential) {
    if (!configured() || !checksKey())
      return KeyCheck.UNKNOWN;
    try {
      return AiTransport.keyCheck(
        transport.status(AiTransport.sibling(endpoint, entry.keyCheck().getPath()), authorization(credential)));
    } catch (AiFailure unsettled) {
      return KeyCheck.UNKNOWN;
    }
  }

  /**
   * Only one finished choice counts: {@code finish_reason} {@code stop}, role {@code assistant}, text content, no tool
   * call and no refusal.
   */
  static JsonNode read(AiTransport.Answer answer, ProviderCredential credential) {
    return read(answer, credential, Set.of("stop"));
  }

  private static JsonNode read(AiTransport.Answer answer, ProviderCredential credential, Set<String> finished) {
    if (answer.status() == 401 || answer.status() == 403)
      throw new AiFailure(AiFailure.Code.AI_PROVIDER_AUTH_FAILED);
    if (answer.status() == 429)
      throw new AiFailure(AiFailure.Code.AI_RATE_LIMITED);
    if (answer.status() != 200)
      throw new AiFailure(AiFailure.Code.AI_UNAVAILABLE);
    if (answer.compressed() || credential.appearsIn(answer.text()))
      throw new AiFailure(AiFailure.Code.AI_INVALID_OUTPUT);
    var choices = AiJson.read(answer.body(), AiFailure.Code.AI_INVALID_OUTPUT).path("choices");
    if (!choices.isArray() || choices.size() != 1)
      throw new AiFailure(AiFailure.Code.AI_INVALID_OUTPUT);
    var message = choices.get(0).path("message");
    if (!finished.contains(choices.get(0).path("finish_reason").asText())
      || !"assistant".equals(message.path("role").asText()) || !message.path("content").isTextual()
      || present(message.path("tool_calls")) || present(message.path("function_call"))
      || present(message.path("refusal")))
      throw new AiFailure(AiFailure.Code.AI_INVALID_OUTPUT);
    var result = AiJson.read(message.get("content").textValue().getBytes(StandardCharsets.UTF_8),
      AiFailure.Code.AI_INVALID_OUTPUT);
    if (!result.isObject())
      throw new AiFailure(AiFailure.Code.AI_INVALID_OUTPUT);
    return result;
  }

  /** Whether a field says anything: providers write "none" as a missing field, null, an empty list or empty text. */
  private static boolean present(JsonNode field) {
    return !field.isMissingNode() && !field.isNull() && !(field.isArray() && field.isEmpty())
      && !(field.isTextual() && field.textValue().isEmpty());
  }

  @Override
  public void close() {
    transport.close();
  }
}
