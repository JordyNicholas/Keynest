package dev.keynest.manager.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.keynest.manager.policy.StatedRules;
import dev.keynest.policy.PasswordPolicy;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * ADR-0042 §6 and §7: one suite over every reviewed Chat Completions entry, against a loopback mock server that answers
 * in the shapes of the providers' own pages, read on December 31, 2026:
 * https://platform.kimi.ai/docs/api/chat, https://docs.mistral.ai/api/endpoint/chat,
 * https://console.groq.com/docs/api-reference and
 * https://openrouter.ai/docs/api/api-reference/chat/send-chat-completion-request; and, read on January 1, 2027:
 * https://docs.together.ai/reference/chat-completions, https://docs.fireworks.ai/api-reference/post-chatcompletions,
 * https://inference-docs.cerebras.ai/api-reference/chat-completions and
 * https://docs.z.ai/api-reference/llm/chat-completion. No real key has been tried.
 */
class ChatProviderTest {
  static final List<ChatProvider.Entry> ENTRIES = List.of(HostedProviders.KIMI, HostedProviders.MISTRAL,
    HostedProviders.GROQ, HostedProviders.OPENROUTER, HostedProviders.TOGETHER, HostedProviders.FIREWORKS,
    HostedProviders.CEREBRAS, HostedProviders.ZAI);
  /** The request fields each provider's page documents, of those Keynest may send. */
  private static final Map<String, List<String>> DOCUMENTED = Map.of("kimi",
    List.of("model", "messages", "max_completion_tokens", "reasoning_effort", "response_format", "stream"), "mistral",
    List.of("model", "messages", "max_tokens", "reasoning_effort", "response_format", "stream"), "groq",
    List.of("model", "messages", "max_completion_tokens", "reasoning_effort", "include_reasoning", "response_format",
      "stream"),
    "openrouter", List.of("model", "messages", "max_tokens", "reasoning", "provider", "response_format", "stream"),
    "together", List.of("model", "messages", "max_tokens", "reasoning", "response_format", "stream"), "fireworks",
    List.of("model", "messages", "max_tokens", "reasoning_effort", "response_format", "stream"), "cerebras",
    List.of("model", "messages", "max_completion_tokens", "reasoning_effort", "reasoning_format", "response_format",
      "stream"),
    "zai", List.of("model", "messages", "max_tokens", "reasoning_effort", "response_format", "stream"));
  private static final String IN_WORDS = "\nAnswer with one JSON object that fits this JSON Schema, and nothing else:\n";
  /** The providers whose page asks for the schema in the instructions. */
  private static final List<String> SCHEMA_IN_WORDS = List.of("together", "fireworks", "zai");
  private final AtomicInteger calls = new AtomicInteger();
  private final AtomicReference<String> requestBody = new AtomicReference<>();
  private final AtomicReference<String> authorization = new AtomicReference<>();
  private final AtomicReference<String> path = new AtomicReference<>();
  private HttpServer server;
  private Handler handler;

  @FunctionalInterface
  private interface Handler {
    void handle(HttpExchange exchange) throws Exception;
  }

  static Stream<ChatProvider.Entry> entries() {
    return ENTRIES.stream();
  }

  @BeforeEach
  void start() throws Exception {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    handler = exchange -> respond(exchange, 200, valid("Policy explanation."));
    server.createContext("/", exchange -> {
      calls.incrementAndGet();
      path.set(exchange.getRequestMethod() + " " + exchange.getRequestURI());
      authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
      requestBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
      try {
        handler.handle(exchange);
      } catch (Exception ignored) {
        exchange.close();
      }
    });
    server.start();
  }

  @AfterEach
  void stop() {
    server.stop(0);
  }

  private ChatProvider provider(ChatProvider.Entry entry, String model, Duration timeout) {
    return new ChatProvider(entry,
      URI.create("http://127.0.0.1:" + server.getAddress().getPort() + entry.endpoint().getPath()), timeout, model);
  }

  private ChatProvider provider(ChatProvider.Entry entry) {
    return provider(entry, entry.about().suggestedModel(), Duration.ofSeconds(2));
  }

  private static PolicyFacts facts() {
    return PolicyFacts.from(PasswordPolicy.defaultPolicy());
  }

  @ParameterizedTest
  @MethodSource("entries")
  void sendsOnlyTheFactsInDocumentedFieldsWithTheKeyInItsHeader(ChatProvider.Entry entry) throws Exception {
    try (var provider = provider(entry); var credential = new ProviderCredential(AiCoreTest.KEY)) {
      assertThat(provider.explain(facts(), credential)).isEqualTo("Policy explanation.");
      assertThat(path.get()).isEqualTo("POST " + entry.endpoint().getPath());
      assertThat(authorization.get()).isEqualTo("Bearer " + AiCoreTest.KEY);
      var body = AiJson.MAPPER.readTree(requestBody.get());
      assertThat(body.fieldNames()).toIterable()
        .containsExactlyInAnyOrderElementsOf(DOCUMENTED.get(entry.about().id()));
      assertThat(body.get("model").textValue()).isEqualTo(entry.about().suggestedModel());
      assertThat(body.get("stream").booleanValue()).isFalse();
      assertThat(body.get("messages").size()).isEqualTo(2);
      assertThat(body.at("/messages/0/role").textValue()).isEqualTo("system");
      assertInstructions(entry, body, OpenAiProvider.EXPLAIN_INSTRUCTIONS, AiExplanation.schema());
      assertThat(body.at("/messages/1/role").textValue()).isEqualTo("user");
      assertThat(AiJson.MAPPER.readTree(body.at("/messages/1/content").textValue()))
        .isEqualTo(AiJson.MAPPER.valueToTree(facts()));
      if (entry == HostedProviders.ZAI) {
        assertThat(body.get("response_format")).isEqualTo(AiJson.MAPPER.readTree("{\"type\":\"json_object\"}"));
      } else {
        assertThat(body.at("/response_format/type").textValue()).isEqualTo("json_schema");
        assertThat(body.at("/response_format/json_schema").fieldNames()).toIterable()
          .containsExactlyInAnyOrderElementsOf(
            entry == HostedProviders.FIREWORKS ? List.of("name", "schema") : List.of("name", "strict", "schema"));
        assertThat(body.at("/response_format/json_schema/strict").asBoolean())
          .isEqualTo(entry != HostedProviders.FIREWORKS);
      }
      assertThat(requestBody.get()).doesNotContain(AiCoreTest.KEY, "metadata", "user_id");
      try (var next = new ProviderCredential("different-synthetic-credential")) {
        provider.explain(facts(), next);
        assertThat(authorization.get()).isEqualTo("Bearer different-synthetic-credential");
      }
      assertThat(calls.get()).isEqualTo(2);
    }
  }

  @ParameterizedTest
  @MethodSource("entries")
  void suggestRulesSendsOnlyTheDelimitedTextAndReadsTheFields(ChatProvider.Entry entry) throws Exception {
    String text = "At least 10 characters, one digit.";
    handler = exchange -> respond(exchange, 200,
      answer("stop", message(RulesFieldsFor.json("minlength: 10; required: digit;"))));
    try (var provider = provider(entry); var credential = new ProviderCredential(AiCoreTest.KEY)) {
      var fields = provider.suggestRules(text, credential);
      assertThat(fields.minLength()).isEqualTo(10);
      assertThat(fields.digit()).isEqualTo(StatedRules.Use.REQUIRED);
      var body = AiJson.MAPPER.readTree(requestBody.get());
      var schema = entry == HostedProviders.CEREBRAS || entry == HostedProviders.FIREWORKS
        ? rulesSchemaWithAnyOf()
        : RulesFields.schema();
      assertInstructions(entry, body, OpenAiProvider.RULES_INSTRUCTIONS, schema);
      assertThat(body.at("/messages/1/content").textValue())
        .isEqualTo("<<<KEYNEST_DATA\n" + text + "\nKEYNEST_DATA>>>");
      if (entry != HostedProviders.ZAI)
        assertThat(body.at("/response_format/json_schema/schema")).isEqualTo(AiJson.MAPPER.valueToTree(schema));
    }
  }

  private static void assertInstructions(ChatProvider.Entry entry, JsonNode body, String instructions,
    Map<String, Object> schema) throws Exception {
    String sent = body.at("/messages/0/content").textValue();
    if (!SCHEMA_IN_WORDS.contains(entry.about().id())) {
      assertThat(sent).isEqualTo(instructions);
      return;
    }
    assertThat(sent).startsWith(instructions + IN_WORDS);
    assertThat(AiJson.MAPPER.readTree(sent.substring((instructions + IN_WORDS).length())))
      .isEqualTo(AiJson.MAPPER.valueToTree(schema));
  }

  /** The same fields, with "or null" written the way the pages of Cerebras, Fireworks AI and Grok document it. */
  static Map<String, Object> rulesSchemaWithAnyOf() {
    return withAnyOf(RulesFields.schema(), List.of("min_length", "max_length", "max_consecutive"),
      List.of("symbols_list", "required_symbols_list"));
  }

  private static Map<String, Object> withAnyOf(Map<String, Object> original, List<String> numbers, List<String> texts) {
    var properties = new LinkedHashMap<String, Object>(asMap(original.get("properties")));
    numbers.forEach(
      name -> properties.put(name, Map.of("anyOf", List.of(Map.of("type", "integer"), Map.of("type", "null")))));
    texts.forEach(
      name -> properties.put(name, Map.of("anyOf", List.of(Map.of("type", "string"), Map.of("type", "null")))));
    var schema = new LinkedHashMap<>(original);
    schema.put("properties", properties);
    return schema;
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> asMap(Object value) {
    return (Map<String, Object>) value;
  }

  /** Together's page lists {@code eos} as a finished answer; nobody else's does. */
  @ParameterizedTest
  @MethodSource("entries")
  void takesEosAsFinishedOnlyFromTogether(ChatProvider.Entry entry) {
    handler = exchange -> respond(exchange, 200, answer("eos", message("{\"explanation\":\"The answer.\"}")));
    try (var provider = provider(entry); var credential = new ProviderCredential(AiCoreTest.KEY)) {
      if (entry == HostedProviders.TOGETHER)
        assertThat(provider.explain(facts(), credential)).isEqualTo("The answer.");
      else
        assertThatThrownBy(() -> provider.explain(facts(), credential)).hasMessage("AI_INVALID_OUTPUT");
    }
  }

  /** ADR-0046 §4: the pasted error goes as the delimited block, with its own instruction and the same schema. */
  @ParameterizedTest
  @MethodSource("entries")
  void readRulesErrorSendsOnlyTheDelimitedTextAndReadsTheFields(ChatProvider.Entry entry) throws Exception {
    String text = "It can't be longer than 18 characters.";
    handler = exchange -> respond(exchange, 200, answer("stop", message(RulesFieldsFor.json("maxlength: 18;"))));
    try (var provider = provider(entry); var credential = new ProviderCredential(AiCoreTest.KEY)) {
      assertThat(provider.readRulesError(text, credential)).isEqualTo(RulesFieldsFor.rules("maxlength: 18;"));
      var body = AiJson.MAPPER.readTree(requestBody.get());
      var schema = entry == HostedProviders.CEREBRAS || entry == HostedProviders.FIREWORKS
        ? rulesSchemaWithAnyOf()
        : RulesFields.schema();
      assertInstructions(entry, body, RulesFields.ERROR_INSTRUCTIONS, schema);
      assertThat(body.at("/messages/1/content").textValue())
        .isEqualTo("<<<KEYNEST_DATA\n" + text + "\nKEYNEST_DATA>>>");
      assertThat(requestBody.get()).doesNotContain(AiCoreTest.KEY);
    }
    handler = exchange -> respond(exchange, 200, answer("stop", message("{\"rules\":\"maxlength: 18;\"}")));
    try (var provider = provider(entry); var credential = new ProviderCredential(AiCoreTest.KEY)) {
      assertThatThrownBy(() -> provider.readRulesError(text, credential)).hasMessage("AI_INVALID_OUTPUT");
    }
  }

  /** ADR-0045 §4: the cleaned notice goes as the delimited block, with its own instruction and schema. */
  @ParameterizedTest
  @MethodSource("entries")
  void readBreachNoticeSendsOnlyTheDelimitedTextAndReadsTheFields(ChatProvider.Entry entry) throws Exception {
    String text = "Fernhollow was breached in March 2026.";
    handler = exchange -> respond(exchange, 200, answer("stop", message(BreachFieldsTest.valid().toString())));
    try (var provider = provider(entry); var credential = new ProviderCredential(AiCoreTest.KEY)) {
      assertThat(provider.readBreachNotice(text, credential))
        .isEqualTo(BreachFieldsTest.read(BreachFieldsTest.valid()));
      var body = AiJson.MAPPER.readTree(requestBody.get());
      var schema = entry == HostedProviders.CEREBRAS || entry == HostedProviders.FIREWORKS
        ? withAnyOf(BreachFields.schema(), List.of("year", "month", "day"), List.of())
        : BreachFields.schema();
      assertInstructions(entry, body, BreachFields.INSTRUCTIONS, schema);
      assertThat(body.at("/messages/1/content").textValue())
        .isEqualTo("<<<KEYNEST_DATA\n" + text + "\nKEYNEST_DATA>>>");
      if (entry != HostedProviders.ZAI)
        assertThat(body.at("/response_format/json_schema/schema")).isEqualTo(AiJson.MAPPER.valueToTree(schema));
      assertThat(requestBody.get()).doesNotContain(AiCoreTest.KEY);
    }
  }

  /** ADR-0042 §7: a known model thinks as little as its page allows; any other gets no setting and more room. */
  @ParameterizedTest
  @MethodSource("entries")
  void asksKnownModelsForTheLeastThinkingAndGivesOthersMoreRoom(ChatProvider.Entry entry) throws Exception {
    assertThat(entry.models()).containsKey(entry.about().suggestedModel());
    for (var known : entry.models().entrySet()) {
      var body = sent(entry, known.getKey());
      known.getValue().fields()
        .forEach((name, value) -> assertThat(body.get(name)).isEqualTo(AiJson.MAPPER.valueToTree(value)));
      assertThat(body.get(entry.tokenField()).intValue()).isEqualTo(known.getValue().always() ? 2048 : 512);
    }
    var body = sent(entry, "someone/other-model:8b");
    assertThat(body.has("reasoning_effort")).isFalse();
    assertThat(body.has("reasoning")).isFalse();
    assertThat(body.get(entry.tokenField()).intValue()).isEqualTo(2048);
    entry.always().forEach((name, value) -> assertThat(body.get(name)).isEqualTo(AiJson.MAPPER.valueToTree(value)));
  }

  private JsonNode sent(ChatProvider.Entry entry, String model) throws Exception {
    try (var provider = provider(entry, model, Duration.ofSeconds(2));
      var credential = new ProviderCredential(AiCoreTest.KEY)) {
      provider.explain(facts(), credential);
      return AiJson.MAPPER.readTree(requestBody.get());
    }
  }

  @org.junit.jupiter.api.Test
  void openRouterIsAlwaysAskedForCompaniesThatKeepNothing() throws Exception {
    for (String model : List.of("openai/gpt-oss-20b", "someone/other-model")) {
      var provider = sent(HostedProviders.OPENROUTER, model).get("provider");
      assertThat(provider)
        .isEqualTo(AiJson.MAPPER.readTree("{\"zdr\":true,\"data_collection\":\"deny\",\"require_parameters\":true}"));
    }
  }

  /** Reasoning comes in a field of its own, under each provider's own name, and is never read. */
  @ParameterizedTest
  @MethodSource("entries")
  void passesOverFieldsBesideTheAnswer(ChatProvider.Entry entry) throws Exception {
    var message = message("{\"explanation\":\"The answer.\"}");
    message.put("reasoning_content", "Thinking.");
    message.put("reasoning", "Thinking.");
    message.put("reasoning_details", List.of(Map.of("type", "reasoning.text", "text", "Thinking.")));
    message.put("tool_calls", null);
    message.put("refusal", null);
    handler = exchange -> respond(exchange, 200, answer("stop", message));
    try (var provider = provider(entry); var credential = new ProviderCredential(AiCoreTest.KEY)) {
      assertThat(provider.explain(facts(), credential)).isEqualTo("The answer.");
    }
    message.put("tool_calls", List.of());
    try (var provider = provider(entry); var credential = new ProviderCredential(AiCoreTest.KEY)) {
      assertThat(provider.explain(facts(), credential)).isEqualTo("The answer.");
    }
  }

  @ParameterizedTest
  @MethodSource("entries")
  void refusesAnythingButOneFinishedTextWithTheExactFields(ChatProvider.Entry entry) throws Exception {
    var good = message("{\"explanation\":\"The answer.\"}");
    var tool = message("{\"explanation\":\"The answer.\"}");
    tool.put("tool_calls", List.of(Map.of("id", "call_1", "type", "function")));
    var function = message("{\"explanation\":\"The answer.\"}");
    function.put("function_call", Map.of("name", "apply"));
    var refusal = message("{\"explanation\":\"The answer.\"}");
    refusal.put("refusal", "No.");
    var chunks = message("");
    chunks.put("content", List.of(Map.of("type", "text", "text", "{\"explanation\":\"The answer.\"}")));
    var empty = message("");
    empty.put("content", null);
    var user = message("{\"explanation\":\"The answer.\"}");
    user.put("role", "user");
    var echo = message("{\"explanation\":\"The answer.\"}");
    echo.put("reasoning_content", "The key is " + AiCoreTest.KEY);
    var bodies = new ArrayList<byte[]>(List.of(answer("length", good), answer("tool_calls", good),
      answer("content_filter", good), answer("model_length", good), answer("sensitive", good), answer("error", good),
      answer(null, good), answer("stop"), answer("stop", good, good), answer("stop", tool), answer("stop", function),
      answer("stop", refusal), answer("stop", chunks), answer("stop", empty), answer("stop", user),
      answer("stop", echo), answer("stop", message("{\"explanation\":\"Text\",\"apply\":true}")),
      answer("stop", message("```json\n{\"explanation\":\"Text\"}\n```")), answer("stop", message("[]")),
      valid("x".repeat(4001)), valid(" "), valid(AiCoreTest.KEY), new byte[32769], bytes("not-json"), bytes("{}"),
      bytes("{\"error\":{\"code\":502,\"message\":\"No.\"}}")));
    for (byte[] body : bodies) {
      handler = exchange -> respond(exchange, 200, body);
      try (var provider = provider(entry); var credential = new ProviderCredential(AiCoreTest.KEY)) {
        assertThatThrownBy(() -> provider.explain(facts(), credential)).hasMessage("AI_INVALID_OUTPUT").hasNoCause();
      }
    }
  }

  @ParameterizedTest
  @MethodSource("entries")
  void mapsErrorsOnceWithoutTheirText(ChatProvider.Entry entry) {
    var codes = Map.of(400, "AI_UNAVAILABLE", 401, "AI_PROVIDER_AUTH_FAILED", 402, "AI_UNAVAILABLE", 403,
      "AI_PROVIDER_AUTH_FAILED", 404, "AI_UNAVAILABLE", 429, "AI_RATE_LIMITED", 500, "AI_UNAVAILABLE", 504,
      "AI_UNAVAILABLE", 302, "AI_UNAVAILABLE");
    codes.forEach((status, code) -> {
      calls.set(0);
      handler = exchange -> respond(exchange, status, bytes("{\"error\":{\"message\":\"Private text.\"}}"));
      try (var provider = provider(entry, entry.about().suggestedModel(), Duration.ofSeconds(10));
        var credential = new ProviderCredential(AiCoreTest.KEY)) {
        assertThatThrownBy(() -> provider.explain(facts(), credential)).as(entry.about().id() + " " + status)
          .isInstanceOf(AiFailure.class).hasMessage(code).hasNoCause();
        assertThat(calls.get()).isEqualTo(1);
      }
    });
  }

  @ParameterizedTest
  @MethodSource("entries")
  void aWrongModelMakesNoRequestAndOnlyTheReviewedAddressIsTaken(ChatProvider.Entry entry) {
    for (String model : List.of("", "bad model", "/model", "model\n", "openai/gpt-oss-20b:online",
      "openai/gpt-oss-20b:Online:free")) {
      try (var provider = provider(entry, model, Duration.ofSeconds(2));
        var credential = new ProviderCredential(AiCoreTest.KEY)) {
        assertThat(provider.configured()).isFalse();
        assertThatThrownBy(() -> provider.explain(facts(), credential)).hasMessage("AI_UNAVAILABLE");
        assertThat(provider.check(credential)).isEqualTo(AiProvider.KeyCheck.UNKNOWN);
      }
    }
    assertThat(calls.get()).isZero();
    assertThat(entry.endpoint().getScheme()).isEqualTo("https");
    if (entry == HostedProviders.ZAI)
      assertThat(entry.keyCheck()).as("its pages document no address for it").isNull();
    else {
      assertThat(entry.keyCheck().getScheme()).isEqualTo("https");
      assertThat(entry.keyCheck().getAuthority()).as("the key goes to one server only")
        .isEqualTo(entry.endpoint().getAuthority());
    }
    String reviewed = entry.endpoint().getPath();
    for (String address : List.of("http://169.254.169.254" + reviewed, "https://example.com" + reviewed,
      entry.endpoint() + "/other", entry.endpoint() + "?x=1", "http://127.0.0.1:1/other"))
      assertThatThrownBy(() -> new ChatProvider(entry, URI.create(address), Duration.ofSeconds(2), "test-model"))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @org.junit.jupiter.api.Test
  void sendsNothingOnceClosedEvenWhenItWasNeverUsed() {
    var provider = provider(HostedProviders.GROQ);
    provider.close();
    provider.close();
    try (var credential = new ProviderCredential(AiCoreTest.KEY)) {
      assertThatThrownBy(() -> provider.explain(facts(), credential)).hasMessage("AI_UNAVAILABLE");
    }
    assertThat(calls.get()).isZero();
  }

  private static Map<String, Object> message(String content) {
    var message = new LinkedHashMap<String, Object>();
    message.put("role", "assistant");
    message.put("content", content);
    return message;
  }

  @SafeVarargs
  private static byte[] answer(String finishReason, Map<String, Object>... messages) throws Exception {
    var choices = Arrays.stream(messages).map(message -> {
      var choice = new LinkedHashMap<String, Object>();
      choice.put("index", 0);
      choice.put("message", message);
      choice.put("finish_reason", finishReason);
      return choice;
    }).toList();
    return AiJson.MAPPER.writeValueAsBytes(Map.of("id", "chatcmpl-1", "object", "chat.completion", "created",
      1_700_000_000, "model", "test", "choices", choices, "usage", Map.of("total_tokens", 18)));
  }

  private static byte[] valid(String explanation) throws Exception {
    return answer("stop", message(AiJson.MAPPER.writeValueAsString(Map.of("explanation", explanation))));
  }

  private static byte[] bytes(String text) {
    return text.getBytes(StandardCharsets.UTF_8);
  }

  private static void respond(HttpExchange exchange, int status, byte[] bytes) throws IOException {
    exchange.getResponseHeaders().add("Content-Type", "application/json");
    exchange.sendResponseHeaders(status, bytes.length);
    exchange.getResponseBody().write(bytes);
    exchange.close();
  }
}
