package dev.keynest.manager.ai;

import com.sun.net.httpserver.HttpServer;

import dev.keynest.manager.policy.StatedRules;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * ADR-0040 §5: the real Gemini adapter against a loopback Gemini, for full-stack tests such as the T11 log canary. Text
 * holding {@code FAIL_UPSTREAM} gets an HTTP 400 that echoes the request and the key, as a hostile or broken upstream
 * might; an explanation request gets {@link #EXPLANATION}; any other text gets {@link #RULES}.
 */
public final class GeminiLoopbackProvider implements AiProvider, AutoCloseable {
  public static final String ID = "canary-gemini";
  public static final String RULES = "minlength: 24; maxlength: 96; required: digit; allowed: lower, digit;";
  public static final String FAIL = "FAIL_UPSTREAM";
  public static final String EXPLANATION = "Gemini explains the selected length and character rules.";
  private final HttpServer server;
  private final GeminiProvider delegate;

  public GeminiLoopbackProvider() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    String path = "/v1beta/models/canary-model:generateContent";
    server.createContext(path, exchange -> {
      String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
      byte[] answer;
      int status = 200;
      if (body.contains(FAIL)) {
        status = 400;
        answer = (body + exchange.getRequestHeaders().getFirst("x-goog-api-key")).getBytes(StandardCharsets.UTF_8);
      } else if (body.contains("Explain only")) {
        answer = AiJson.MAPPER.writeValueAsBytes(Map.of("candidates", List.of(Map.of("finishReason", "STOP", "content",
          Map.of("role", "model", "parts", List.of(Map.of("text", "{\"explanation\":\"" + EXPLANATION + "\"}")))))));
      } else {
        answer = AiJson.MAPPER.writeValueAsBytes(Map.of("candidates", List.of(Map.of("finishReason", "STOP", "content",
          Map.of("role", "model", "parts", List.of(Map.of("text", RulesFieldsFor.json(RULES))))))));
      }
      exchange.getResponseHeaders().add("Content-Type", "application/json");
      exchange.sendResponseHeaders(status, answer.length);
      exchange.getResponseBody().write(answer);
      exchange.close();
    });
    server.start();
    delegate = new GeminiProvider(URI.create("http://127.0.0.1:" + server.getAddress().getPort() + path),
      Duration.ofSeconds(5), "canary-model");
  }

  @Override
  public String id() {
    return ID;
  }

  @Override
  public String name() {
    return delegate.name();
  }

  @Override
  public boolean configured() {
    return delegate.configured();
  }

  @Override
  public String explain(PolicyFacts facts, ProviderCredential credential) {
    return delegate.explain(facts, credential);
  }

  @Override
  public StatedRules suggestRules(String ruleText, ProviderCredential credential) {
    return delegate.suggestRules(ruleText, credential);
  }

  @Override
  public StatedRules readRulesError(String error, ProviderCredential credential) {
    return delegate.readRulesError(error, credential);
  }

  @Override
  public BreachFields readBreachNotice(String cleaned, ProviderCredential credential) {
    return delegate.readBreachNotice(cleaned, credential);
  }

  @Override
  public KeyCheck check(ProviderCredential credential) {
    return delegate.check(credential);
  }

  @Override
  public void close() {
    delegate.close();
    server.stop(0);
  }
}
