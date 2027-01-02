package dev.keynest.manager.ai;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.keynest.manager.policy.StatedRules;
import dev.keynest.policy.PasswordPolicy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OpenAiProviderTest {
  private HttpServer server;
  private URI endpoint;
  private final AtomicInteger calls = new AtomicInteger();
  private final AtomicReference<String> authorization = new AtomicReference<>();
  private final AtomicReference<String> requestBody = new AtomicReference<>();
  private Handler handler;

  @FunctionalInterface
  interface Handler {
    void handle(HttpExchange exchange) throws Exception;
  }

  @BeforeEach
  void start() throws Exception {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    endpoint = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v1/responses");
    handler = exchange -> respond(exchange, 200, valid("Policy explanation."));
    server.createContext("/v1/responses", exchange -> {
      calls.incrementAndGet();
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

  private OpenAiProvider provider(Duration timeout) {
    return new OpenAiProvider(endpoint, timeout, "test-model");
  }
  private PolicyFacts facts() {
    return PolicyFacts.from(PasswordPolicy.defaultPolicy());
  }

  @Test
  void sendsOnlyProjectionAndExplicitTransportControlsWithoutCredentialReuse() throws Exception {
    try (var provider = provider(Duration.ofSeconds(2)); var credential = new ProviderCredential(AiCoreTest.KEY)) {
      assertThat(provider.explain(facts(), credential)).isEqualTo("Policy explanation.");
      assertThat(authorization.get()).isEqualTo("Bearer " + AiCoreTest.KEY);
      var body = AiJson.MAPPER.readTree(requestBody.get());
      assertThat(body.get("store").booleanValue()).isFalse();
      assertThat(body.get("stream").booleanValue()).isFalse();
      assertThat(body.get("max_output_tokens").intValue()).isEqualTo(2048);
      assertThat(body.has("reasoning")).isFalse();
      assertThat(body.get("tools").isEmpty()).isTrue();
      assertThat(body.at("/text/format/strict").booleanValue()).isTrue();
      assertThat(AiJson.MAPPER.readTree(body.get("input").textValue())).isEqualTo(AiJson.MAPPER.valueToTree(facts()));
      assertThat(requestBody.get()).doesNotContain(AiCoreTest.KEY, "description", "bannedRegexes",
        "previous_response_id", "conversation");
      try (var next = new ProviderCredential("different-synthetic-credential")) {
        provider.explain(facts(), next);
        assertThat(authorization.get()).isEqualTo("Bearer different-synthetic-credential");
      }
      assertThat(calls.get()).isEqualTo(2);
    }
  }

  @ParameterizedTest
  @CsvSource({"401,AI_PROVIDER_AUTH_FAILED", "403,AI_PROVIDER_AUTH_FAILED", "429,AI_RATE_LIMITED", "500,AI_UNAVAILABLE",
    "302,AI_UNAVAILABLE"})
  void sanitizesUpstreamErrorsWithoutRetry(int status, String code) {
    handler = exchange -> respond(exchange, status, AiCoreTest.KEY);
    try (var provider = provider(Duration.ofSeconds(2)); var credential = new ProviderCredential(AiCoreTest.KEY)) {
      assertThatThrownBy(() -> provider.explain(facts(), credential)).isInstanceOf(AiFailure.class).hasMessage(code)
        .hasNoCause();
      assertThat(calls.get()).isEqualTo(1);
    }
  }

  /** ADR-0039 §7: the shared transport tries once more after a server error, for OpenAI as for Gemini. */
  @Test
  void triesOnceMoreAfterAServerError() {
    handler = exchange -> {
      if (calls.get() == 1)
        respond(exchange, 503, "{}");
      else
        respond(exchange, 200, valid("Policy explanation."));
    };
    AiCallTrace.start();
    try (var provider = provider(Duration.ofSeconds(10)); var credential = new ProviderCredential(AiCoreTest.KEY)) {
      assertThat(provider.explain(PolicyFacts.from(dev.keynest.policy.PasswordPolicy.defaultPolicy()), credential))
        .isEqualTo("Policy explanation.");
      assertThat(calls.get()).isEqualTo(2);
    } finally {
      assertThat(AiCallTrace.finish()).isEqualTo(new AiCallTrace.Call(200, 2));
    }
  }

  @Test
  void neverFollowsRedirects() {
    var redirected = new AtomicInteger();
    server.createContext("/leak", exchange -> {
      redirected.incrementAndGet();
      exchange.close();
    });
    handler = exchange -> {
      exchange.getResponseHeaders().add("Location", endpoint.resolve("/leak").toString());
      respond(exchange, 302, "");
    };
    try (var provider = provider(Duration.ofSeconds(2)); var credential = new ProviderCredential(AiCoreTest.KEY)) {
      assertThatThrownBy(() -> provider.explain(facts(), credential)).hasMessage("AI_UNAVAILABLE");
      assertThat(redirected.get()).isZero();
    }
  }

  @Test
  void doesNotInheritTheGlobalProxySelector() {
    var selected = new AtomicInteger();
    ProxySelector original = ProxySelector.getDefault();
    ProxySelector.setDefault(new ProxySelector() {
      @Override
      public List<Proxy> select(URI uri) {
        // The selector is JVM-wide; count only lookups for this provider's endpoint, not unrelated threads (#440 CI).
        if (uri.getPort() == endpoint.getPort() && "127.0.0.1".equals(uri.getHost()))
          selected.incrementAndGet();
        return List.of(Proxy.NO_PROXY);
      }
      @Override
      public void connectFailed(URI uri, SocketAddress address, IOException failure) {
      }
    });
    try (var provider = provider(Duration.ofSeconds(2)); var credential = new ProviderCredential(AiCoreTest.KEY)) {
      provider.explain(facts(), credential);
      assertThat(selected.get()).isZero();
    } finally {
      ProxySelector.setDefault(original);
    }
  }

  @Test
  void boundsBodiesAndRejectsMalformedExtraToolAndReflectedContent() throws Exception {
    for (byte[] invalid : List.of(new byte[32769], "not-json".getBytes(StandardCharsets.UTF_8), valid("x".repeat(4001)),
      valid(AiCoreTest.KEY),
      "{\"status\":\"completed\",\"output\":[{\"type\":\"function_call\"}]}".getBytes(StandardCharsets.UTF_8),
      response("{\"explanation\":\"Text\",\"apply\":true}"),
      response("{\"explanation\":\"first\",\"explanation\":\"second\"}"))) {
      handler = exchange -> respond(exchange, 200, invalid);
      try (var provider = provider(Duration.ofSeconds(2)); var credential = new ProviderCredential(AiCoreTest.KEY)) {
        assertThatThrownBy(() -> provider.explain(facts(), credential)).hasMessage("AI_INVALID_OUTPUT").hasNoCause();
      }
    }
  }

  @Test
  void timesOutEvenWhenResponseHeadersHaveArrived() {
    var headersSent = new AtomicBoolean();
    handler = exchange -> {
      byte[] bytes = valid("Policy explanation.");
      exchange.sendResponseHeaders(200, bytes.length);
      exchange.getResponseBody().write(bytes, 0, 1);
      exchange.getResponseBody().flush();
      headersSent.set(true);
      Thread.sleep(1200);
      exchange.getResponseBody().write(bytes, 1, bytes.length - 1);
      exchange.close();
    };
    try (var provider = provider(Duration.ofSeconds(1)); var credential = new ProviderCredential(AiCoreTest.KEY)) {
      assertThatThrownBy(() -> provider.explain(facts(), credential)).hasMessage("AI_TIMEOUT").hasNoCause();
      assertThat(headersSent.get()).isTrue();
      assertThat(calls.get()).isLessThanOrEqualTo(1);
    }
  }

  @Test
  void concurrentInvocationsDoNotMixCredentials() throws Exception {
    handler = exchange -> {
      String key = exchange.getRequestHeaders().getFirst("Authorization");
      respond(exchange, 200, valid(key.equals("Bearer first-synthetic-key") ? "first response" : "second response"));
    };
    try (var provider = provider(Duration.ofSeconds(2));
      var first = new ProviderCredential("first-synthetic-key");
      var second = new ProviderCredential("second-synthetic-key");
      var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
      var one = executor.submit(() -> provider.explain(facts(), first));
      var two = executor.submit(() -> provider.explain(facts(), second));
      assertThat(one.get()).isEqualTo("first response");
      assertThat(two.get()).isEqualTo("second response");
      assertThat(calls.get()).isEqualTo(2);
    }
  }

  @Test
  void rejectsUnexpectedCompression() {
    handler = exchange -> {
      exchange.getResponseHeaders().set("Content-Encoding", "gzip");
      respond(exchange, 200, valid("Policy explanation."));
    };
    try (var provider = provider(Duration.ofSeconds(2)); var credential = new ProviderCredential(AiCoreTest.KEY)) {
      assertThatThrownBy(() -> provider.explain(facts(), credential)).hasMessage("AI_INVALID_OUTPUT");
    }
  }

  @Test
  void interruptionIsPreservedAndMissingModelMakesZeroRequests() {
    try (var credential = new ProviderCredential(AiCoreTest.KEY);
      var provider = new OpenAiProvider(endpoint, Duration.ofSeconds(2), "")) {
      assertThatThrownBy(() -> provider.explain(facts(), credential)).hasMessage("AI_UNAVAILABLE");
      assertThat(calls.get()).isZero();
    }
    try (var credential = new ProviderCredential(AiCoreTest.KEY); var provider = provider(Duration.ofSeconds(2))) {
      Thread.currentThread().interrupt();
      try {
        assertThatThrownBy(() -> provider.explain(facts(), credential)).hasMessage("AI_UNAVAILABLE");
        assertThat(Thread.currentThread().isInterrupted()).isTrue();
      } finally {
        Thread.interrupted();
      }
    }
  }

  @Test
  void testSeamCannotPointAtArbitraryDestinations() {
    assertThatThrownBy(
      () -> new OpenAiProvider(URI.create("http://169.254.169.254/v1/responses"), Duration.ofSeconds(2), "test"))
      .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new OpenAiProvider(endpoint, Duration.ofSeconds(16), "test"))
      .isInstanceOf(IllegalArgumentException.class);
  }

  /** ADR-0046 §4: the pasted error goes as the delimited block, with its own instruction and the same schema. */
  @Test
  void readRulesErrorSendsOnlyTheDelimitedTextAndReadsTheFields() throws Exception {
    String text = "It can't be longer than 18 characters.";
    handler = exchange -> respond(exchange, 200, response(RulesFieldsFor.json("maxlength: 18;")));
    try (var provider = provider(Duration.ofSeconds(2)); var credential = new ProviderCredential(AiCoreTest.KEY)) {
      assertThat(provider.readRulesError(text, credential)).isEqualTo(RulesFieldsFor.rules("maxlength: 18;"));
      var body = AiJson.MAPPER.readTree(requestBody.get());
      assertThat(body.get("instructions").textValue()).isEqualTo(RulesFields.ERROR_INSTRUCTIONS);
      assertThat(body.get("input").textValue()).isEqualTo("<<<KEYNEST_DATA\n" + text + "\nKEYNEST_DATA>>>");
      assertThat(body.at("/text/format/schema")).isEqualTo(AiJson.MAPPER.valueToTree(RulesFields.schema()));
      assertThat(requestBody.get()).doesNotContain(AiCoreTest.KEY);
    }
    handler = exchange -> respond(exchange, 200, response("{\"rules\":\"maxlength: 18;\"}"));
    try (var provider = provider(Duration.ofSeconds(2)); var credential = new ProviderCredential(AiCoreTest.KEY)) {
      assertThatThrownBy(() -> provider.readRulesError(text, credential)).hasMessage("AI_INVALID_OUTPUT");
    }
  }

  /** ADR-0045 §4: the cleaned notice goes as the delimited block, with its own instruction and schema. */
  @Test
  void readBreachNoticeSendsOnlyTheDelimitedTextAndReadsTheFields() throws Exception {
    String text = "Fernhollow was breached in March 2026.";
    handler = exchange -> respond(exchange, 200, response(BreachFieldsTest.valid().toString()));
    try (var provider = provider(Duration.ofSeconds(2)); var credential = new ProviderCredential(AiCoreTest.KEY)) {
      assertThat(provider.readBreachNotice(text, credential))
        .isEqualTo(BreachFieldsTest.read(BreachFieldsTest.valid()));
      var body = AiJson.MAPPER.readTree(requestBody.get());
      assertThat(body.get("instructions").textValue()).isEqualTo(BreachFields.INSTRUCTIONS);
      assertThat(body.get("input").textValue()).isEqualTo("<<<KEYNEST_DATA\n" + text + "\nKEYNEST_DATA>>>");
      assertThat(body.at("/text/format/name").textValue()).isEqualTo("keynest_breach_notice");
      assertThat(AiJson.MAPPER.convertValue(body.at("/text/format/schema"), java.util.Map.class))
        .isEqualTo(AiJson.MAPPER.convertValue(BreachFields.schema(), java.util.Map.class));
      assertThat(requestBody.get()).doesNotContain(AiCoreTest.KEY);
    }
    var wrong = BreachFieldsTest.valid().put("passwords", "perhaps").toString();
    handler = exchange -> respond(exchange, 200, response(wrong));
    try (var provider = provider(Duration.ofSeconds(2)); var credential = new ProviderCredential(AiCoreTest.KEY)) {
      assertThatThrownBy(() -> provider.readBreachNotice(text, credential)).hasMessage("AI_INVALID_OUTPUT");
    }
  }

  @Test
  void suggestRulesSendsOnlyTheDelimitedTextAndReadsTheFields() throws Exception {
    String text = "At least 10 characters, one digit.";
    handler = exchange -> respond(exchange, 200, response(RulesFieldsFor.json("minlength: 10; required: digit;")));
    try (var provider = provider(Duration.ofSeconds(2)); var credential = new ProviderCredential(AiCoreTest.KEY)) {
      var fields = provider.suggestRules(text, credential);
      assertThat(fields.minLength()).isEqualTo(10);
      assertThat(fields.digit()).isEqualTo(StatedRules.Use.REQUIRED);
      var body = AiJson.MAPPER.readTree(requestBody.get());
      assertThat(body.get("input").textValue()).isEqualTo("<<<KEYNEST_DATA\n" + text + "\nKEYNEST_DATA>>>");
      assertThat(body.get("store").booleanValue()).isFalse();
      assertThat(body.get("max_output_tokens").intValue()).isEqualTo(2048);
      assertThat(body.has("reasoning")).isFalse();
      assertThat(body.get("tools").isEmpty()).isTrue();
      assertThat(body.at("/text/format/strict").booleanValue()).isTrue();
      assertThat(body.at("/text/format/schema/properties/min_length/type").toString())
        .isEqualTo("[\"integer\",\"null\"]");
      assertThat(body.at("/text/format/schema/required").size()).isEqualTo(RulesFields.NAMES.size());
      assertThat(body.at("/text/format/schema/additionalProperties").booleanValue()).isFalse();
      assertThat(requestBody.get()).doesNotContain(AiCoreTest.KEY, "previous_response_id", "conversation");
    }
  }

  /** ADR-0042 §7: reasoning counts against the output tokens, so it is off where the model's page says it can be. */
  @ParameterizedTest
  @CsvSource({"gpt-6-luna,true", "gpt-6-sol,true", "gpt-6-astra,false", "gpt-6-luna-2027-01-01,false"})
  void turnsReasoningOffOnlyForModelsKnownToTakeIt(String model, boolean off) throws Exception {
    try (var provider = new OpenAiProvider(endpoint, Duration.ofSeconds(2), model);
      var credential = new ProviderCredential(AiCoreTest.KEY)) {
      provider.explain(facts(), credential);
      var body = AiJson.MAPPER.readTree(requestBody.get());
      assertThat(body.at("/reasoning/effort").asText()).isEqualTo(off ? "none" : "");
      assertThat(body.get("max_output_tokens").intValue()).isEqualTo(off ? 512 : 2048);
      // Only fields on OpenAI's Responses reference page.
      assertThat(body.fieldNames()).toIterable().isSubsetOf("model", "store", "stream", "max_output_tokens",
        "reasoning", "tools", "instructions", "input", "text");
    }
  }

  /**
   * ADR-0042 §7: DeepSeek takes the same shape without the fields its page doesn't document
   * (https://api-docs.deepseek.com/api/create-response.md, read December 31, 2026).
   */
  @Test
  void sendsDeepSeekOnlyTheFieldsItDocuments() throws Exception {
    server.createContext("/responses", exchange -> {
      authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
      requestBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
      try {
        respond(exchange, 200, output(List.of(message("{\"explanation\":\"The answer.\"}", "final_answer"))));
      } catch (Exception ignored) {
        exchange.close();
      }
    });
    for (String model : List.of("deepseek-flash", "deepseek-other")) {
      boolean off = model.equals("deepseek-flash");
      try (
        var provider = new OpenAiProvider(HostedProviders.DEEPSEEK, endpoint.resolve("/responses"),
          Duration.ofSeconds(2), model);
        var credential = new ProviderCredential(AiCoreTest.KEY)) {
        assertThat(provider.id()).isEqualTo("deepseek");
        assertThat(provider.explain(facts(), credential)).isEqualTo("The answer.");
        assertThat(authorization.get()).isEqualTo("Bearer " + AiCoreTest.KEY);
        var body = AiJson.MAPPER.readTree(requestBody.get());
        assertThat(body.fieldNames()).toIterable().isSubsetOf("model", "stream", "max_output_tokens", "reasoning",
          "instructions", "input", "text");
        assertThat(body.at("/reasoning/effort").asText()).isEqualTo(off ? "none" : "");
        assertThat(body.get("max_output_tokens").intValue()).isEqualTo(off ? 512 : 2048);
        assertThat(body.at("/text/format").fieldNames()).toIterable().containsExactlyInAnyOrder("type", "name",
          "schema");
      }
    }
    assertThatThrownBy(() -> new OpenAiProvider(HostedProviders.DEEPSEEK, endpoint, Duration.ofSeconds(2), "test"))
      .as("another provider's path").isInstanceOf(IllegalArgumentException.class);
  }

  /**
   * ADR-0042 §7: Grok takes the same shape without an empty tools list, and only {@code grok-4.3} answers without
   * thinking (https://docs.grok.com/developers/rest-api-reference/inference/responses and
   * https://docs.grok.com/developers/model-capabilities/text/reasoning.md, read January 1, 2027).
   */
  @Test
  void sendsGrokOnlyTheFieldsItDocuments() throws Exception {
    handler = exchange -> respond(exchange, 200,
      output(List.of(message("{\"explanation\":\"The answer.\"}", "final_answer"))));
    for (String model : List.of("grok-4.3", "grok-4.7")) {
      boolean off = model.equals("grok-4.3");
      try (var provider = new OpenAiProvider(HostedProviders.XAI, endpoint, Duration.ofSeconds(2), model);
        var credential = new ProviderCredential(AiCoreTest.KEY)) {
        assertThat(provider.id()).isEqualTo("xai");
        assertThat(provider.explain(facts(), credential)).isEqualTo("The answer.");
        assertThat(authorization.get()).isEqualTo("Bearer " + AiCoreTest.KEY);
        var body = AiJson.MAPPER.readTree(requestBody.get());
        assertThat(body.fieldNames()).toIterable().isSubsetOf("model", "store", "stream", "max_output_tokens",
          "reasoning", "instructions", "input", "text");
        assertThat(body.get("store").booleanValue()).isFalse();
        assertThat(body.at("/reasoning/effort").asText()).isEqualTo(off ? "none" : "");
        assertThat(body.get("max_output_tokens").intValue()).isEqualTo(off ? 512 : 2048);
        assertThat(body.at("/text/format/strict").booleanValue()).isTrue();
      }
    }
    handler = exchange -> respond(exchange, 200,
      output(List.of(message(RulesFieldsFor.json("minlength: 10;"), "final_answer"))));
    try (var provider = new OpenAiProvider(HostedProviders.XAI, endpoint, Duration.ofSeconds(2), "grok-4.3");
      var credential = new ProviderCredential(AiCoreTest.KEY)) {
      assertThat(provider.suggestRules("At least 10 characters.", credential).minLength()).isEqualTo(10);
      assertThat(AiJson.MAPPER.readTree(requestBody.get()).at("/text/format/schema"))
        .isEqualTo(AiJson.MAPPER.valueToTree(ChatProviderTest.rulesSchemaWithAnyOf()));
    }
  }

  /**
   * OpenAI's text guide (https://developers.openai.com/api/docs/guides/text.md, read December 31, 2026): the output
   * "often has more than one item in it". The phases are those of its Java library's ResponseOutputMessage.Phase.
   */
  @Test
  void passesOverReasoningAndWorkingNotes() throws Exception {
    var reasoning = Map.of("type", "reasoning", "id", "rs_1", "summary", List.of(), "encrypted_content", "opaque");
    var note = message("Working on it.", "commentary");
    var answer = message("{\"explanation\":\"The answer.\"}", "final_answer");
    var plain = message("{\"explanation\":\"The answer.\"}", null);
    for (var output : List.of(List.of(reasoning, answer), List.of(note, answer), List.of(reasoning, note, answer),
      List.of(answer, note), List.of(reasoning, plain))) {
      byte[] body = output(output);
      handler = exchange -> respond(exchange, 200, body);
      try (var provider = provider(Duration.ofSeconds(2)); var credential = new ProviderCredential(AiCoreTest.KEY)) {
        assertThat(provider.explain(facts(), credential)).isEqualTo("The answer.");
      }
    }
  }

  @Test
  void refusesAnswersThatAreNotExactlyOneFinalMessage() throws Exception {
    var note = message("{\"explanation\":\"Only a note.\"}", "commentary");
    var answer = message("{\"explanation\":\"The answer.\"}", "final_answer");
    var plain = message("{\"explanation\":\"The answer.\"}", null);
    var unknown = message("{\"explanation\":\"The answer.\"}", "something_new");
    Map<String, Object> refusal = Map.of("type", "message", "role", "assistant", "content",
      List.of(Map.of("type", "refusal", "refusal", "No.")));
    for (var output : List.<List<Map<String, Object>>>of(List.of(), List.of(note), List.of(answer, answer),
      List.of(answer, plain), List.of(unknown), List.of(Map.of("type", "function_call"), answer), List.of(refusal),
      List.of(message("The key is " + AiCoreTest.KEY, "commentary"), answer))) {
      byte[] body = output(output);
      handler = exchange -> respond(exchange, 200, body);
      try (var provider = provider(Duration.ofSeconds(2)); var credential = new ProviderCredential(AiCoreTest.KEY)) {
        assertThatThrownBy(() -> provider.explain(facts(), credential)).hasMessage("AI_INVALID_OUTPUT").hasNoCause();
      }
    }
    byte[] cutOff = AiJson.MAPPER.writeValueAsBytes(Map.of("status", "incomplete", "output", List.of(answer)));
    handler = exchange -> respond(exchange, 200, cutOff);
    try (var provider = provider(Duration.ofSeconds(2)); var credential = new ProviderCredential(AiCoreTest.KEY)) {
      assertThatThrownBy(() -> provider.explain(facts(), credential)).hasMessage("AI_INVALID_OUTPUT");
    }
  }

  @Test
  void suggestRulesSaysWhenTheTextHasNoRules() throws Exception {
    handler = exchange -> respond(exchange, 200, response(RulesFieldsFor.json(RulesFieldsFor.none())));
    try (var provider = provider(Duration.ofSeconds(2)); var credential = new ProviderCredential(AiCoreTest.KEY)) {
      assertThat(provider.suggestRules("Welcome!", credential).found()).isFalse();
    }
  }

  @Test
  void suggestRulesRefusesOtherShapesLongTextAndTheKey() throws Exception {
    for (byte[] invalid : List.of(
      response(RulesFieldsFor.json("minlength: 10; required: digit;").replace("}", ",\"apply\":true}")),
      response(
        RulesFieldsFor.json("minlength: 10; required: digit;").replace("\"min_length\":10", "\"min_length\":\"10\"")),
      response(RulesFieldsFor.json("minlength: 10; required: digit;").replace("\"digit\":\"required\"",
        "\"digit\":\"always\"")),
      response(RulesFieldsFor.json("minlength: 10; required: digit;").replace(",\"max_consecutive\":null", "")),
      response(RulesFieldsFor.json("minlength: 10; required: digit;").replace("\"symbols_list\":null",
        "\"symbols_list\":\"" + "!".repeat(201) + "\"")),
      response(RulesFieldsFor.json("minlength: 10; required: digit;").replace("\"symbols_list\":null",
        "\"symbols_list\":\"" + AiCoreTest.KEY + "\"")),
      response("{\"rules\":\"minlength: 10;\"}"), valid("an explanation instead"),
      "not-json".getBytes(StandardCharsets.UTF_8))) {
      handler = exchange -> respond(exchange, 200, invalid);
      try (var provider = provider(Duration.ofSeconds(2)); var credential = new ProviderCredential(AiCoreTest.KEY)) {
        assertThatThrownBy(() -> provider.suggestRules("8 or more", credential)).hasMessage("AI_INVALID_OUTPUT")
          .hasNoCause();
      }
    }
  }

  private static Map<String, Object> message(String text, String phase) {
    var message = new java.util.LinkedHashMap<String, Object>();
    message.put("type", "message");
    message.put("role", "assistant");
    if (phase != null)
      message.put("phase", phase);
    message.put("content", List.of(Map.of("type", "output_text", "text", text)));
    return message;
  }

  private static byte[] output(Object items) throws Exception {
    return AiJson.MAPPER.writeValueAsBytes(Map.of("status", "completed", "output", items));
  }

  private static byte[] valid(String explanation) throws Exception {
    return response(AiJson.MAPPER.writeValueAsString(Map.of("explanation", explanation)));
  }

  private static byte[] response(String text) throws Exception {
    return AiJson.MAPPER.writeValueAsBytes(Map.of("status", "completed", "output", List.of(Map.of("type", "message",
      "role", "assistant", "content", List.of(Map.of("type", "output_text", "text", text))))));
  }

  private static void respond(HttpExchange exchange, int status, String body) throws IOException {
    respond(exchange, status, body.getBytes(StandardCharsets.UTF_8));
  }

  private static void respond(HttpExchange exchange, int status, byte[] bytes) throws IOException {
    exchange.getResponseHeaders().add("Content-Type", "application/json");
    exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
    if (bytes.length > 0)
      exchange.getResponseBody().write(bytes);
    exchange.close();
  }
}
