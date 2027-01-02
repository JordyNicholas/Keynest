package dev.keynest.manager.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * ADR-0042 §6 and §7: the Anthropic adapter against a loopback mock server that answers in the shapes of Anthropic's own
 * pages, read on December 31, 2026: https://platform.claude.com/docs/en/build-with-claude/handling-stop-reasons for the
 * answers and https://platform.claude.com/docs/en/api/errors for the errors. No real key has been tried.
 */
class AnthropicProviderTest {
  private static final String MODEL = "claude-haiku-5-5";
  /** The body fields on https://platform.claude.com/docs/en/api/http/messages/create that Keynest may send. */
  private static final String[] FIELDS = {"model", "max_tokens", "stream", "thinking", "system", "messages",
    "output_config"};
  private final AtomicInteger calls = new AtomicInteger();
  private final AtomicReference<String> requestBody = new AtomicReference<>();
  private final AtomicReference<String> key = new AtomicReference<>();
  private final AtomicReference<String> version = new AtomicReference<>();
  private final AtomicReference<String> authorization = new AtomicReference<>();
  private HttpServer server;
  private URI endpoint;
  private Handler handler;

  @FunctionalInterface
  private interface Handler {
    void handle(HttpExchange exchange) throws Exception;
  }

  @BeforeEach
  void start() throws Exception {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    endpoint = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v1/messages");
    handler = exchange -> respond(exchange, 200, valid("Policy explanation."));
    server.createContext("/v1/messages", exchange -> {
      calls.incrementAndGet();
      key.set(exchange.getRequestHeaders().getFirst("x-api-key"));
      version.set(exchange.getRequestHeaders().getFirst("anthropic-version"));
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

  private AnthropicProvider provider(Duration timeout) {
    return new AnthropicProvider(endpoint, timeout, MODEL);
  }

  private static PolicyFacts facts() {
    return PolicyFacts.from(PasswordPolicy.defaultPolicy());
  }

  @Test
  void sendsOnlyTheFactsWithTheKeyInItsHeaderAndNoCredentialReuse() throws Exception {
    try (var provider = provider(Duration.ofSeconds(2)); var credential = new ProviderCredential(AiCoreTest.KEY)) {
      assertThat(provider.explain(facts(), credential)).isEqualTo("Policy explanation.");
      assertThat(key.get()).isEqualTo(AiCoreTest.KEY);
      assertThat(version.get()).isEqualTo("2026-10-21");
      assertThat(authorization.get()).isNull();
      var body = AiJson.MAPPER.readTree(requestBody.get());
      assertThat(body.fieldNames()).toIterable().containsExactlyInAnyOrder(FIELDS);
      assertThat(body.get("model").textValue()).isEqualTo(MODEL);
      assertThat(body.get("stream").booleanValue()).isFalse();
      assertThat(body.get("system").textValue()).isEqualTo(OpenAiProvider.EXPLAIN_INSTRUCTIONS);
      assertThat(body.get("messages").size()).isEqualTo(1);
      assertThat(body.at("/messages/0/role").textValue()).isEqualTo("user");
      assertThat(AiJson.MAPPER.readTree(body.at("/messages/0/content").textValue()))
        .isEqualTo(AiJson.MAPPER.valueToTree(facts()));
      assertThat(body.at("/output_config/format/type").textValue()).isEqualTo("json_schema");
      assertThat(body.at("/output_config/format/schema/additionalProperties").booleanValue()).isFalse();
      assertThat(requestBody.get()).doesNotContain(AiCoreTest.KEY, "cache_control", "metadata", "description");
      try (var next = new ProviderCredential("different-synthetic-credential")) {
        provider.explain(facts(), next);
        assertThat(key.get()).isEqualTo("different-synthetic-credential");
      }
      assertThat(calls.get()).isEqualTo(2);
    }
  }

  /** ADR-0046 §4: the pasted error goes as the delimited block, with its own instruction and the same schema. */
  @Test
  void readRulesErrorSendsOnlyTheDelimitedTextAndReadsTheFields() throws Exception {
    String text = "It can't be longer than 18 characters.";
    handler = exchange -> respond(exchange, 200, message("end_turn", text(RulesFieldsFor.json("maxlength: 18;"))));
    try (var provider = provider(Duration.ofSeconds(2)); var credential = new ProviderCredential(AiCoreTest.KEY)) {
      assertThat(provider.readRulesError(text, credential)).isEqualTo(RulesFieldsFor.rules("maxlength: 18;"));
      var body = AiJson.MAPPER.readTree(requestBody.get());
      assertThat(body.get("system").textValue()).isEqualTo(RulesFields.ERROR_INSTRUCTIONS);
      assertThat(body.at("/messages/0/content").textValue())
        .isEqualTo("<<<KEYNEST_DATA\n" + text + "\nKEYNEST_DATA>>>");
      assertThat(body.at("/output_config/format/schema")).isEqualTo(AiJson.MAPPER.valueToTree(RulesFields.schema()));
      assertThat(requestBody.get()).doesNotContain(AiCoreTest.KEY);
    }
    handler = exchange -> respond(exchange, 200, message("end_turn", text("{\"rules\":\"maxlength: 18;\"}")));
    try (var provider = provider(Duration.ofSeconds(2)); var credential = new ProviderCredential(AiCoreTest.KEY)) {
      assertThatThrownBy(() -> provider.readRulesError(text, credential)).hasMessage("AI_INVALID_OUTPUT");
    }
  }

  /** ADR-0045 §4: the cleaned notice goes as the delimited block, with its own instruction and schema. */
  @Test
  void readBreachNoticeSendsOnlyTheDelimitedTextAndReadsTheFields() throws Exception {
    String text = "Fernhollow was breached in March 2026.";
    handler = exchange -> respond(exchange, 200, message("end_turn", text(BreachFieldsTest.valid().toString())));
    try (var provider = provider(Duration.ofSeconds(2)); var credential = new ProviderCredential(AiCoreTest.KEY)) {
      assertThat(provider.readBreachNotice(text, credential))
        .isEqualTo(BreachFieldsTest.read(BreachFieldsTest.valid()));
      var body = AiJson.MAPPER.readTree(requestBody.get());
      assertThat(body.get("system").textValue()).isEqualTo(BreachFields.INSTRUCTIONS);
      assertThat(body.at("/messages/0/content").textValue())
        .isEqualTo("<<<KEYNEST_DATA\n" + text + "\nKEYNEST_DATA>>>");
      assertThat(AiJson.MAPPER.convertValue(body.at("/output_config/format/schema"), java.util.Map.class))
        .isEqualTo(AiJson.MAPPER.convertValue(BreachFields.schema(), java.util.Map.class));
      assertThat(requestBody.get()).doesNotContain(AiCoreTest.KEY);
    }
    var wrong = BreachFieldsTest.valid().put("passwords", "perhaps").toString();
    handler = exchange -> respond(exchange, 200, message("end_turn", text(wrong)));
    try (var provider = provider(Duration.ofSeconds(2)); var credential = new ProviderCredential(AiCoreTest.KEY)) {
      assertThatThrownBy(() -> provider.readBreachNotice(text, credential)).hasMessage("AI_INVALID_OUTPUT");
    }
  }

  @Test
  void suggestRulesSendsOnlyTheDelimitedTextAndReadsTheFields() throws Exception {
    String text = "At least 10 characters, one digit.";
    handler = exchange -> respond(exchange, 200,
      message("end_turn", text(RulesFieldsFor.json("minlength: 10; required: digit;"))));
    try (var provider = provider(Duration.ofSeconds(2)); var credential = new ProviderCredential(AiCoreTest.KEY)) {
      var fields = provider.suggestRules(text, credential);
      assertThat(fields.minLength()).isEqualTo(10);
      assertThat(fields.digit()).isEqualTo(StatedRules.Use.REQUIRED);
      var body = AiJson.MAPPER.readTree(requestBody.get());
      assertThat(body.get("system").textValue()).isEqualTo(OpenAiProvider.RULES_INSTRUCTIONS);
      assertThat(body.at("/messages/0/content").textValue())
        .isEqualTo("<<<KEYNEST_DATA\n" + text + "\nKEYNEST_DATA>>>");
      var schema = body.at("/output_config/format/schema");
      assertThat(AiJson.MAPPER.convertValue(schema, Map.class))
        .isEqualTo(AiJson.MAPPER.convertValue(RulesFields.schema(), Map.class));
      // Anthropic takes at most 16 fields that may be null, and every field here is required.
      int mayBeNull = 0;
      for (var property : schema.get("properties"))
        mayBeNull += property.get("type").isArray() ? 1 : 0;
      assertThat(mayBeNull).isLessThanOrEqualTo(16);
      assertThat(schema.get("required").size()).isEqualTo(schema.get("properties").size());
    }
  }

  /** ADR-0042 §7: thinking counts against the output tokens, so it is off where Anthropic's page says it can be. */
  @ParameterizedTest
  @CsvSource({"claude-haiku-5-5,true", "claude-opus-5,true", "claude-sonnet-5-6,false", "claude-opus-5-6,false",
    "claude-haiku-6,false"})
  void turnsThinkingOffOnlyForModelsKnownToTakeIt(String model, boolean off) throws Exception {
    try (var provider = new AnthropicProvider(endpoint, Duration.ofSeconds(2), model);
      var credential = new ProviderCredential(AiCoreTest.KEY)) {
      provider.explain(facts(), credential);
      var body = AiJson.MAPPER.readTree(requestBody.get());
      assertThat(body.at("/thinking/type").asText()).isEqualTo(off ? "disabled" : "");
      assertThat(body.has("thinking")).isEqualTo(off);
      assertThat(body.get("max_tokens").intValue()).isEqualTo(off ? 512 : 2048);
      assertThat(body.fieldNames()).toIterable().isSubsetOf(FIELDS);
    }
  }

  @Test
  void passesOverThinkingBeforeTheAnswer() throws Exception {
    Map<String, Object> thinking = Map.of("type", "thinking", "thinking", "", "signature", "opaque");
    Map<String, Object> redacted = Map.of("type", "redacted_thinking", "data", "opaque");
    byte[] body = message("end_turn", thinking, redacted, text("{\"explanation\":\"The answer.\"}"));
    handler = exchange -> respond(exchange, 200, body);
    try (var provider = provider(Duration.ofSeconds(2)); var credential = new ProviderCredential(AiCoreTest.KEY)) {
      assertThat(provider.explain(facts(), credential)).isEqualTo("The answer.");
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"max_tokens", "stop_sequence", "tool_use", "pause_turn", "refusal",
    "model_context_window_exceeded", "server_timeout", "schema_enforcement_failed", "something_new", ""})
  void refusesAnAnswerThatDidNotEndByItself(String reason) throws Exception {
    byte[] body = message(reason, text("{\"explanation\":\"Looks complete.\"}"));
    assertRefused(body);
  }

  @Test
  void refusesAnythingButOneTextBlockWithTheExactFields() throws Exception {
    var answer = text("{\"explanation\":\"The answer.\"}");
    Map<String, Object> tool = Map.of("type", "tool_use", "id", "toolu_1", "name", "apply", "input", Map.of());
    Map<String, Object> thinking = Map.of("type", "thinking", "thinking", "The key is " + AiCoreTest.KEY);
    for (byte[] body : List.of(message("end_turn"), message("end_turn", answer, answer),
      message("end_turn", tool, answer), message("end_turn", answer, tool), message("end_turn", thinking, answer),
      message("end_turn", answer, Map.of("type", "thinking", "thinking", "")),
      message("end_turn", Map.of("type", "text")), message("end_turn", text("{\"explanation\":\"Text\",\"apply\":1}")),
      message("end_turn", text("{\"explanation\":\"first\",\"explanation\":\"second\"}")),
      message("end_turn", text("Here is the JSON: {\"explanation\":\"Text\"}")), message("end_turn", text("[]")),
      valid("x".repeat(4001)), valid(" "), valid(AiCoreTest.KEY), new byte[32769], bytes("not-json"), bytes("{}"),
      bytes("{\"type\":\"error\",\"error\":{\"type\":\"api_error\",\"message\":\"No.\"}}")))
      assertRefused(body);
  }

  private void assertRefused(byte[] body) {
    handler = exchange -> respond(exchange, 200, body);
    try (var provider = provider(Duration.ofSeconds(2)); var credential = new ProviderCredential(AiCoreTest.KEY)) {
      assertThatThrownBy(() -> provider.explain(facts(), credential)).hasMessage("AI_INVALID_OUTPUT").hasNoCause();
    }
  }

  @ParameterizedTest
  @CsvSource({"401,authentication_error,AI_PROVIDER_AUTH_FAILED", "403,permission_error,AI_PROVIDER_AUTH_FAILED",
    "429,rate_limit_error,AI_RATE_LIMITED", "400,invalid_request_error,AI_UNAVAILABLE",
    "402,billing_error,AI_UNAVAILABLE", "404,not_found_error,AI_UNAVAILABLE", "413,request_too_large,AI_UNAVAILABLE",
    "500,api_error,AI_UNAVAILABLE", "504,timeout_error,AI_UNAVAILABLE", "302,redirect,AI_UNAVAILABLE"})
  void mapsDocumentedErrorsOnceWithoutTheirText(int status, String type, String code) throws Exception {
    byte[] body = AiJson.MAPPER.writeValueAsBytes(
      Map.of("type", "error", "error", Map.of("type", type, "message", "Private text."), "request_id", "req_1"));
    handler = exchange -> respond(exchange, status, body);
    try (var provider = provider(Duration.ofSeconds(10)); var credential = new ProviderCredential(AiCoreTest.KEY)) {
      assertThatThrownBy(() -> provider.explain(facts(), credential)).isInstanceOf(AiFailure.class).hasMessage(code)
        .hasNoCause();
      assertThat(calls.get()).isEqualTo(1);
    }
  }

  /** ADR-0042 §7: 529 means that Anthropic was temporarily overloaded, so it gets the one more attempt of a 503. */
  @Test
  void triesOnceMoreWhenAnthropicIsOverloaded() {
    handler = exchange -> {
      if (calls.get() == 1)
        respond(exchange, 529, bytes("{\"type\":\"error\",\"error\":{\"type\":\"overloaded_error\"}}"));
      else
        respond(exchange, 200, valid("Policy explanation."));
    };
    AiCallTrace.start();
    try (var provider = provider(Duration.ofSeconds(10)); var credential = new ProviderCredential(AiCoreTest.KEY)) {
      assertThat(provider.explain(facts(), credential)).isEqualTo("Policy explanation.");
      assertThat(calls.get()).isEqualTo(2);
    } finally {
      assertThat(AiCallTrace.finish()).isEqualTo(new AiCallTrace.Call(200, 2));
    }
  }

  @Test
  void aMissingOrWrongModelMakesNoRequest() {
    for (String model : List.of("", "bad/model", "claude?x=1")) {
      try (var provider = new AnthropicProvider(endpoint, Duration.ofSeconds(2), model);
        var credential = new ProviderCredential(AiCoreTest.KEY)) {
        assertThat(provider.configured()).isFalse();
        assertThatThrownBy(() -> provider.explain(facts(), credential)).hasMessage("AI_UNAVAILABLE");
        assertThat(provider.check(credential)).isEqualTo(AiProvider.KeyCheck.UNKNOWN);
      }
    }
    assertThat(calls.get()).isZero();
  }

  @Test
  void testSeamCannotPointAtArbitraryDestinations() {
    for (String address : List.of("http://169.254.169.254/v1/messages", "https://api.anthropic.com.example/v1/messages",
      "http://127.0.0.1:1/v1/other", "http://127.0.0.1:1/v1/messages?x=1", "https://127.0.0.1:1/v1/messages"))
      assertThatThrownBy(() -> new AnthropicProvider(URI.create(address), Duration.ofSeconds(2), MODEL))
        .isInstanceOf(IllegalArgumentException.class);
  }

  private static Map<String, Object> text(String text) {
    var block = new LinkedHashMap<String, Object>();
    block.put("type", "text");
    block.put("text", text);
    block.put("citations", null);
    return block;
  }

  @SafeVarargs
  private static byte[] message(String stopReason, Map<String, Object>... content) throws Exception {
    var message = new LinkedHashMap<String, Object>();
    message.put("id", "msg_01234");
    message.put("type", "message");
    message.put("role", "assistant");
    message.put("model", MODEL);
    message.put("content", new ArrayList<>(List.of(content)));
    message.put("stop_reason", stopReason);
    message.put("stop_sequence", null);
    message.put("stop_details", null);
    message.put("usage", Map.of("input_tokens", 100, "output_tokens", 50));
    return AiJson.MAPPER.writeValueAsBytes(message);
  }

  private static byte[] valid(String explanation) throws Exception {
    return message("end_turn", text(AiJson.MAPPER.writeValueAsString(Map.of("explanation", explanation))));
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
