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
 * ADR-0042 §6: the real Anthropic adapter against a loopback Anthropic, for the T11 log canary. Text holding
 * {@code FAIL_UPSTREAM} gets an HTTP 400 that echoes the request and the key, as a hostile or broken upstream might; any
 * other text gets {@link #RULES}.
 */
public final class AnthropicLoopbackProvider implements AiProvider, AutoCloseable {
  public static final String ID = "canary-anthropic";
  public static final String RULES = "minlength: 25; maxlength: 95; required: digit; allowed: lower, digit;";
  public static final String FAIL = "FAIL_UPSTREAM";
  private final HttpServer server;
  private final AnthropicProvider delegate;

  public AnthropicLoopbackProvider() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/v1/messages", exchange -> {
      String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
      boolean fail = body.contains(FAIL);
      byte[] answer = fail
        ? (body + exchange.getRequestHeaders().getFirst("x-api-key")).getBytes(StandardCharsets.UTF_8)
        : AiJson.MAPPER.writeValueAsBytes(Map.of("type", "message", "role", "assistant", "stop_reason", "end_turn",
          "content", List.of(Map.of("type", "text", "text", RulesFieldsFor.json(RULES)))));
      exchange.getResponseHeaders().add("Content-Type", "application/json");
      exchange.sendResponseHeaders(fail ? 400 : 200, answer.length);
      exchange.getResponseBody().write(answer);
      exchange.close();
    });
    server.start();
    delegate = new AnthropicProvider(URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v1/messages"),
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
