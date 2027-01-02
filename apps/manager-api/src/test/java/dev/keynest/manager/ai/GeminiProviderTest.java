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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** ADR-0040 §5: the Gemini adapter against a loopback mock server, with the same bounds as the OpenAI adapter. */
class GeminiProviderTest {
  private static final String MODEL = "test-model";
  private static final String PATH = "/v1beta/models/" + MODEL + ":generateContent";
  private HttpServer server;
  private URI endpoint;
  private final AtomicInteger calls = new AtomicInteger();
  private final AtomicReference<String> key = new AtomicReference<>();
  private final AtomicReference<String> authorization = new AtomicReference<>();
  private final AtomicReference<String> requestUri = new AtomicReference<>();
  private final AtomicReference<String> requestBody = new AtomicReference<>();
  private Handler handler;

  @FunctionalInterface
  interface Handler {
    void handle(HttpExchange exchange) throws Exception;
  }

  @BeforeEach
  void start() throws Exception {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    endpoint = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + PATH);
    handler = exchange -> respond(exchange, 200, valid("Policy explanation."));
    server.createContext("/v1beta/models/", exchange -> {
      calls.incrementAndGet();
      key.set(exchange.getRequestHeaders().getFirst("x-goog-api-key"));
      authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
      requestUri.set(exchange.getRequestURI().toString());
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

  private GeminiProvider provider(Duration timeout) {
    return new GeminiProvider(endpoint, timeout, MODEL);
  }
  private PolicyFacts facts() {
    return PolicyFacts.from(PasswordPolicy.defaultPolicy());
  }

  @Test
  void sendsTheFactsWithTheKeyOnlyInItsHeaderAndNeverReusesAKey() throws Exception {
    try (var provider = provider(Duration.ofSeconds(2)); var credential = new ProviderCredential(AiCoreTest.KEY)) {
      assertThat(provider.id()).isEqualTo("gemini");
      assertThat(provider.name()).isEqualTo("Google Gemini");
      assertThat(provider.configured()).isTrue();
      assertThat(provider.explain(facts(), credential)).isEqualTo("Policy explanation.");
      assertThat(key.get()).isEqualTo(AiCoreTest.KEY);
      assertThat(authorization.get()).isNull();
      assertThat(requestUri.get()).isEqualTo(PATH).doesNotContain(AiCoreTest.KEY, "key=");
      var body = AiJson.MAPPER.readTree(requestBody.get());
      assertThat(body.at("/systemInstruction/parts/0/text").textValue()).isEqualTo(OpenAiProvider.EXPLAIN_INSTRUCTIONS)
        .contains("maxAgeDays is only a suggested time", "Leave out minCategories");
      assertThat(body.get("contents").size()).isEqualTo(1);
      assertThat(body.at("/contents/0/role").textValue()).isEqualTo("user");
      assertThat(body.at("/contents/0/parts").size()).isEqualTo(1);
      assertThat(AiJson.MAPPER.readTree(body.at("/contents/0/parts/0/text").textValue()))
        .isEqualTo(AiJson.MAPPER.valueToTree(facts()));
      var generation = body.get("generationConfig");
      assertThat(generation.get("responseMimeType").textValue()).isEqualTo("application/json");
      assertThat(generation.at("/responseJsonSchema/required/0").textValue()).isEqualTo("explanation");
      assertThat(generation.at("/responseJsonSchema/additionalProperties").booleanValue()).isFalse();
      assertThat(generation.get("maxOutputTokens").intValue()).isEqualTo(2048);
      assertThat(generation.get("candidateCount").intValue()).isEqualTo(1);
      assertThat(generation.has("thinkingConfig")).isFalse();
      assertThat(body.size()).isEqualTo(3);
      assertThat(requestBody.get()).doesNotContain(AiCoreTest.KEY, "tools", "cachedContent", "googleSearch",
        "description", "bannedRegexes");
      try (var next = new ProviderCredential("different-synthetic-credential")) {
        provider.explain(facts(), next);
        assertThat(key.get()).isEqualTo("different-synthetic-credential");
      }
      assertThat(calls.get()).isEqualTo(2);
    }
  }

  @Test
  void turnsThinkingDownToTheLeastEachFamilyAllows() {
    assertThat(GeminiProvider.thinking("gemini-2.5-flash")).isEqualTo(Map.of("thinkingBudget", 0));
    assertThat(GeminiProvider.thinking("gemini-2.5-flash-lite")).isEqualTo(Map.of("thinkingBudget", 0));
    assertThat(GeminiProvider.thinking("gemini-2.5-pro")).isEqualTo(Map.of("thinkingBudget", 128));
    for (String minimal : List.of("gemini-3-flash", "gemini-3.5-flash", "gemini-3.6-flash", "gemini-3.5-flash-lite",
      "gemini-3.1-flash-lite", "gemini-3.6-flash-preview"))
      assertThat(GeminiProvider.thinking(minimal)).as(minimal).isEqualTo(Map.of("thinkingLevel", "minimal"));
    for (String low : List.of("gemini-3.8-flash", "gemini-3.7-flash", "gemini-3.1-pro", "gemini-3.1-flash-lite-image"))
      assertThat(GeminiProvider.thinking(low)).as(low).isEqualTo(Map.of("thinkingLevel", "low"));
    assertThat(GeminiProvider.thinking("gemma-4-27b")).isNull();
    assertThat(GeminiProvider.thinking("gemini-2.5-flash-image")).isNull();
  }

  @Test
  void sendsTheThinkingSettingForAKnownFamily() throws Exception {
    String model = "gemini-3.6-flash";
    var gemini = URI
      .create("http://127.0.0.1:" + server.getAddress().getPort() + "/v1beta/models/" + model + ":generateContent");
    try (var provider = new GeminiProvider(gemini, Duration.ofSeconds(2), model);
      var credential = new ProviderCredential(AiCoreTest.KEY)) {
      provider.explain(facts(), credential);
      assertThat(
        AiJson.MAPPER.readTree(requestBody.get()).at("/generationConfig/thinkingConfig/thinkingLevel").textValue())
        .isEqualTo("minimal");
      assertThat(AiJson.MAPPER.readTree(requestBody.get()).at("/generationConfig/maxOutputTokens").intValue())
        .isEqualTo(512);
    }
  }

  @ParameterizedTest
  @CsvSource(delimiter = '|', value = {"401|{}|AI_PROVIDER_AUTH_FAILED", "403|{}|AI_PROVIDER_AUTH_FAILED",
    "400|{\"error\":{\"details\":[{\"reason\":\"API_KEY_INVALID\"}]}}|AI_PROVIDER_AUTH_FAILED",
    "400|{\"error\":{\"message\":\"API_KEY_INVALID\",\"details\":[{\"reason\":\"OTHER\"}]}}|AI_UNAVAILABLE",
    "400|not json|AI_UNAVAILABLE", "429|{}|AI_RATE_LIMITED", "500|{}|AI_UNAVAILABLE", "302|{}|AI_UNAVAILABLE"})
  void mapsUpstreamErrorsWithoutRetryOrProviderText(int status, String body, String code) {
    handler = exchange -> respond(exchange, status, body + AiCoreTest.KEY);
    if (body.startsWith("{"))
      handler = exchange -> respond(exchange, status, body);
    try (var provider = provider(Duration.ofSeconds(2)); var credential = new ProviderCredential(AiCoreTest.KEY)) {
      assertThatThrownBy(() -> provider.explain(facts(), credential)).isInstanceOf(AiFailure.class).hasMessage(code)
        .hasNoCause();
      assertThat(calls.get()).isEqualTo(1);
    }
  }

  /** ADR-0039 §7: a provider that gave no answer it can have run gets one more attempt, and the trace says so. */
  @ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(ints = {502, 503, 529})
  void triesOnceMoreAfterAServerErrorAndRecordsTheCall(int status) {
    handler = exchange -> {
      if (calls.get() == 1)
        respond(exchange, status, "{}");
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
  void stopsAfterTheSecondAttemptAndRecordsTheStatus() {
    handler = exchange -> respond(exchange, 503, "{}");
    AiCallTrace.start();
    try (var provider = provider(Duration.ofSeconds(10)); var credential = new ProviderCredential(AiCoreTest.KEY)) {
      assertThatThrownBy(() -> provider.explain(facts(), credential)).hasMessage("AI_UNAVAILABLE").hasNoCause();
      assertThat(calls.get()).isEqualTo(2);
    } finally {
      assertThat(AiCallTrace.finish()).isEqualTo(new AiCallTrace.Call(503, 2));
    }
  }

  /** ADR-0042 §7: the shared transport takes the provider's own word that trying again won't help. */
  @ParameterizedTest
  @CsvSource({"502,false,1", "503,False,1", "529,false,1", "503,true,2", "500,true,1", "429,true,1"})
  void neverTriesAgainWhenTheProviderSaysNotTo(int status, String shouldRetry, int attempts) {
    handler = exchange -> {
      exchange.getResponseHeaders().add("x-should-retry", shouldRetry);
      respond(exchange, status, "{}");
    };
    AiCallTrace.start();
    try (var provider = provider(Duration.ofSeconds(10)); var credential = new ProviderCredential(AiCoreTest.KEY)) {
      assertThatThrownBy(() -> provider.explain(facts(), credential)).isInstanceOf(AiFailure.class).hasNoCause();
      assertThat(calls.get()).isEqualTo(attempts);
    } finally {
      assertThat(AiCallTrace.finish()).isEqualTo(new AiCallTrace.Call(status, attempts));
    }
  }

  /** A refused key, a quota, a bad request, a 500 or a 504 is never sent again: the provider may have run it. */
  @ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(ints = {400, 401, 429, 500, 504})
  void neverTriesAgainAfterAnAnswerTheProviderGave(int status) {
    handler = exchange -> respond(exchange, status, "{}");
    AiCallTrace.start();
    try (var provider = provider(Duration.ofSeconds(10)); var credential = new ProviderCredential(AiCoreTest.KEY)) {
      assertThatThrownBy(() -> provider.explain(facts(), credential)).isInstanceOf(AiFailure.class);
      assertThat(calls.get()).isEqualTo(1);
    } finally {
      assertThat(AiCallTrace.finish()).isEqualTo(new AiCallTrace.Call(status, 1));
    }
  }

  @Test
  void aRefusedConnectionIsTriedOnceMoreAndRecordedAsNoAnswer() throws Exception {
    URI closed;
    try (var socket = new java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))) {
      closed = URI.create("http://127.0.0.1:" + socket.getLocalPort() + endpoint.getPath());
    }
    AiCallTrace.start();
    long started = System.nanoTime();
    try (var provider = new GeminiProvider(closed, Duration.ofSeconds(10), MODEL);
      var credential = new ProviderCredential(AiCoreTest.KEY)) {
      assertThatThrownBy(() -> provider.explain(facts(), credential)).hasMessage("AI_UNAVAILABLE").hasNoCause();
    } finally {
      assertThat(AiCallTrace.finish()).isEqualTo(new AiCallTrace.Call(0, 2));
    }
    assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(10));
  }

  @Test
  void bothAttemptsShareOneTotalLimit() {
    handler = exchange -> {
      if (calls.get() == 1) {
        try {
          Thread.sleep(5_500);
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
        }
      }
      respond(exchange, 503, "{}");
    };
    long started = System.nanoTime();
    try (var provider = provider(Duration.ofSeconds(10)); var credential = new ProviderCredential(AiCoreTest.KEY)) {
      assertThatThrownBy(() -> provider.explain(facts(), credential)).hasMessage("AI_UNAVAILABLE");
      assertThat(calls.get()).isEqualTo(1);
    }
    assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(10));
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
  void refusesEveryAnswerThatIsNotOneTextPartWithTheSchemasOneField() throws Exception {
    var text = Map.<String, Object>of("text", "{\"explanation\":\"Text\"}");
    for (byte[] invalid : List.of(new byte[32769], "not-json".getBytes(StandardCharsets.UTF_8), valid("x".repeat(4001)),
      valid(AiCoreTest.KEY), valid(" "), json(Map.of("promptFeedback", Map.of("blockReason", "SAFETY"))),
      json(Map.of("candidates", List.of(), "promptFeedback", Map.of("blockReason", "OTHER"))),
      answer("SAFETY", "model", List.of(text)), answer("MAX_TOKENS", "model", List.of(text)),
      answer("RECITATION", "model", List.of(text)), answer("STOP", "user", List.of(text)),
      answer("STOP", "model", List.of(text, text)), answer("STOP", "model", List.of()),
      answer("STOP", "model", List.of(Map.of("text", "{\"explanation\":\"Text\"}", "thought", true))),
      answer("STOP", "model", List.of(Map.of("text", "{\"explanation\":\"Text\"}", "thought", "yes"))),
      answer("STOP", "model", List.of(Map.of("functionCall", Map.of("name", "apply")))),
      answer("STOP", "model", List.of(Map.of("text", "{\"explanation\":\"Text\"}", "functionCall", Map.of()))),
      json(Map.of("candidates",
        List.of(candidate("STOP", "model", List.of(text)), candidate("STOP", "model", List.of(text))))),
      part("{\"explanation\":\"Text\",\"apply\":true}"), part("{\"explanation\":\"first\",\"explanation\":\"x\"}"),
      part("[\"Text\"]"), part("{\"explanation\":7}"))) {
      handler = exchange -> respond(exchange, 200, invalid);
      try (var provider = provider(Duration.ofSeconds(2)); var credential = new ProviderCredential(AiCoreTest.KEY)) {
        assertThatThrownBy(() -> provider.explain(facts(), credential)).hasMessage("AI_INVALID_OUTPUT").hasNoCause();
      }
    }
  }

  @Test
  void acceptsAThoughtSignatureAndIgnoresTheFieldsAroundTheAnswer() throws Exception {
    var root = new LinkedHashMap<String, Object>();
    root.put("candidates", List.of(candidate("STOP", "model",
      List.of(Map.of("text", "{\"explanation\":\"Signed.\"}", "thoughtSignature", "c2lnbmF0dXJl", "thought", false)))));
    root.put("usageMetadata", Map.of("thoughtsTokenCount", 12));
    root.put("modelVersion", MODEL);
    root.put("responseId", "synthetic-response-id");
    handler = exchange -> respond(exchange, 200, json(root));
    try (var provider = provider(Duration.ofSeconds(2)); var credential = new ProviderCredential(AiCoreTest.KEY)) {
      assertThat(provider.explain(facts(), credential)).isEqualTo("Signed.");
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
      String sent = exchange.getRequestHeaders().getFirst("x-goog-api-key");
      respond(exchange, 200, valid(sent.equals("first-synthetic-key") ? "first response" : "second response"));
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
  void noModelMeansNotConfiguredAndZeroRequests() {
    for (String model : List.of("", "models/x", "x:streamGenerateContent", "x%2F..", "x?key=1")) {
      try (var credential = new ProviderCredential(AiCoreTest.KEY);
        var provider = new GeminiProvider(null, Duration.ofSeconds(2), model)) {
        assertThat(provider.configured()).as(model).isFalse();
        assertThatThrownBy(() -> provider.explain(facts(), credential)).hasMessage("AI_UNAVAILABLE");
      }
    }
    assertThat(calls.get()).isZero();
    try (var provider = new GeminiProvider(null, Duration.ofSeconds(2), "gemini-3.6-flash")) {
      assertThat(provider.configured()).isTrue();
    }
  }

  @Test
  void testSeamCannotPointAtArbitraryDestinations() {
    int port = server.getAddress().getPort();
    for (String other : List.of("http://169.254.169.254" + PATH,
      "http://127.0.0.1:" + port + "/v1beta/models/other-model:generateContent",
      "http://127.0.0.1:" + port + PATH + "?alt=sse", "https://example.com" + PATH))
      assertThatThrownBy(() -> new GeminiProvider(URI.create(other), Duration.ofSeconds(2), MODEL)).as(other)
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new GeminiProvider(endpoint, Duration.ofSeconds(2), ""))
      .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new GeminiProvider(endpoint, Duration.ofSeconds(16), MODEL))
      .isInstanceOf(IllegalArgumentException.class);
  }

  /** ADR-0046 §4: the pasted error goes as the delimited block, with its own instruction and the same schema. */
  @Test
  void readRulesErrorSendsOnlyTheDelimitedTextAndReadsTheFields() throws Exception {
    String text = "It can't be longer than 18 characters.";
    handler = exchange -> respond(exchange, 200, part(RulesFieldsFor.json("maxlength: 18;")));
    try (var provider = provider(Duration.ofSeconds(2)); var credential = new ProviderCredential(AiCoreTest.KEY)) {
      assertThat(provider.readRulesError(text, credential)).isEqualTo(RulesFieldsFor.rules("maxlength: 18;"));
      var body = AiJson.MAPPER.readTree(requestBody.get());
      assertThat(body.at("/systemInstruction/parts/0/text").textValue()).isEqualTo(RulesFields.ERROR_INSTRUCTIONS);
      assertThat(body.at("/contents/0/parts/0/text").textValue())
        .isEqualTo("<<<KEYNEST_DATA\n" + text + "\nKEYNEST_DATA>>>");
      assertThat(body.at("/generationConfig/responseJsonSchema"))
        .isEqualTo(AiJson.MAPPER.valueToTree(RulesFields.schema()));
      assertThat(requestBody.get()).doesNotContain(AiCoreTest.KEY);
    }
    handler = exchange -> respond(exchange, 200, part("{\"rules\":\"maxlength: 18;\"}"));
    try (var provider = provider(Duration.ofSeconds(2)); var credential = new ProviderCredential(AiCoreTest.KEY)) {
      assertThatThrownBy(() -> provider.readRulesError(text, credential)).hasMessage("AI_INVALID_OUTPUT");
    }
  }

  /** ADR-0045 §4: the cleaned notice goes as the delimited block, with its own instruction and schema. */
  @Test
  void readBreachNoticeSendsOnlyTheDelimitedTextAndReadsTheFields() throws Exception {
    String text = "Fernhollow was breached in March 2026.";
    handler = exchange -> respond(exchange, 200, part(BreachFieldsTest.valid().toString()));
    try (var provider = provider(Duration.ofSeconds(2)); var credential = new ProviderCredential(AiCoreTest.KEY)) {
      assertThat(provider.readBreachNotice(text, credential))
        .isEqualTo(BreachFieldsTest.read(BreachFieldsTest.valid()));
      var body = AiJson.MAPPER.readTree(requestBody.get());
      assertThat(body.at("/systemInstruction/parts/0/text").textValue()).isEqualTo(BreachFields.INSTRUCTIONS);
      assertThat(body.at("/contents/0/parts/0/text").textValue())
        .isEqualTo("<<<KEYNEST_DATA\n" + text + "\nKEYNEST_DATA>>>");
      assertThat(AiJson.MAPPER.convertValue(body.at("/generationConfig/responseJsonSchema"), java.util.Map.class))
        .isEqualTo(AiJson.MAPPER.convertValue(BreachFields.schema(), java.util.Map.class));
      assertThat(requestBody.get()).doesNotContain(AiCoreTest.KEY);
    }
    var wrong = BreachFieldsTest.valid().put("passwords", "perhaps").toString();
    handler = exchange -> respond(exchange, 200, part(wrong));
    try (var provider = provider(Duration.ofSeconds(2)); var credential = new ProviderCredential(AiCoreTest.KEY)) {
      assertThatThrownBy(() -> provider.readBreachNotice(text, credential)).hasMessage("AI_INVALID_OUTPUT");
    }
  }

  @Test
  void suggestRulesSendsOnlyTheDelimitedTextAndReadsTheFields() throws Exception {
    String text = "At least 10 characters, one digit.";
    handler = exchange -> respond(exchange, 200, part(RulesFieldsFor.json("minlength: 10; required: digit;")));
    try (var provider = provider(Duration.ofSeconds(2)); var credential = new ProviderCredential(AiCoreTest.KEY)) {
      var fields = provider.suggestRules(text, credential);
      assertThat(fields.minLength()).isEqualTo(10);
      assertThat(fields.digit()).isEqualTo(StatedRules.Use.REQUIRED);
      var body = AiJson.MAPPER.readTree(requestBody.get());
      assertThat(body.at("/systemInstruction/parts/0/text").textValue()).isEqualTo(OpenAiProvider.RULES_INSTRUCTIONS);
      assertThat(body.at("/contents/0/parts/0/text").textValue())
        .isEqualTo("<<<KEYNEST_DATA\n" + text + "\nKEYNEST_DATA>>>");
      assertThat(body.at("/generationConfig/responseJsonSchema/properties/min_length/type").toString())
        .isEqualTo("[\"integer\",\"null\"]");
      assertThat(body.at("/generationConfig/responseJsonSchema/required").size()).isEqualTo(RulesFields.NAMES.size());
      assertThat(body.at("/generationConfig/responseJsonSchema/additionalProperties").booleanValue()).isFalse();
      assertThat(body.at("/generationConfig/maxOutputTokens").intValue()).isEqualTo(2048);
      assertThat(requestBody.get()).doesNotContain(AiCoreTest.KEY, "tools", "cachedContent");
    }
  }

  @Test
  void suggestRulesSaysWhenTheTextHasNoRules() throws Exception {
    handler = exchange -> respond(exchange, 200, part(RulesFieldsFor.json(RulesFieldsFor.none())));
    try (var provider = provider(Duration.ofSeconds(2)); var credential = new ProviderCredential(AiCoreTest.KEY)) {
      assertThat(provider.suggestRules("Welcome!", credential).found()).isFalse();
    }
  }

  @Test
  void suggestRulesRefusesOtherShapesLongTextAndTheKey() throws Exception {
    for (byte[] invalid : List.of(
      part(RulesFieldsFor.json("minlength: 10; required: digit;").replace("}", ",\"apply\":true}")),
      part(
        RulesFieldsFor.json("minlength: 10; required: digit;").replace("\"min_length\":10", "\"min_length\":\"10\"")),
      part(RulesFieldsFor.json("minlength: 10; required: digit;").replace("\"digit\":\"required\"",
        "\"digit\":\"always\"")),
      part(RulesFieldsFor.json("minlength: 10; required: digit;").replace(",\"max_consecutive\":null", "")),
      part(RulesFieldsFor.json("minlength: 10; required: digit;").replace("\"symbols_list\":null",
        "\"symbols_list\":\"" + "!".repeat(201) + "\"")),
      part(RulesFieldsFor.json("minlength: 10; required: digit;").replace("\"symbols_list\":null",
        "\"symbols_list\":\"" + AiCoreTest.KEY + "\"")),
      part("{\"rules\":\"minlength: 10;\"}"), valid("an explanation instead"),
      "not-json".getBytes(StandardCharsets.UTF_8))) {
      handler = exchange -> respond(exchange, 200, invalid);
      try (var provider = provider(Duration.ofSeconds(2)); var credential = new ProviderCredential(AiCoreTest.KEY)) {
        assertThatThrownBy(() -> provider.suggestRules("8 or more", credential))
          .describedAs(new String(invalid, StandardCharsets.UTF_8)).hasMessage("AI_INVALID_OUTPUT").hasNoCause();
      }
    }
  }

  private static byte[] valid(String explanation) throws Exception {
    return part(AiJson.MAPPER.writeValueAsString(Map.of("explanation", explanation)));
  }

  private static byte[] part(String text) throws Exception {
    return answer("STOP", "model", List.of(Map.of("text", text)));
  }

  private static Map<String, Object> candidate(String finish, String role, List<Map<String, Object>> parts) {
    return Map.of("finishReason", finish, "index", 0, "content", Map.of("role", role, "parts", parts));
  }

  private static byte[] answer(String finish, String role, List<Map<String, Object>> parts) throws Exception {
    return json(Map.of("candidates", List.of(candidate(finish, role, parts))));
  }

  private static byte[] json(Object value) throws Exception {
    return AiJson.MAPPER.writeValueAsBytes(value);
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
