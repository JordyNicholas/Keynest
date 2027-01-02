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
import java.util.function.Function;

/**
 * ADR-0042 §6: the adapters that several providers share, each against a loopback server, for the T11 log canary. Text
 * holding {@code FAIL_UPSTREAM} gets an HTTP 400 that echoes the request and the key, as a hostile or broken upstream
 * might; any other text gets {@link #RULES}.
 */
public final class AdapterLoopbackProvider implements AiProvider, AutoCloseable {
  public static final String RULES = "minlength: 26; maxlength: 94; required: digit; allowed: lower, digit;";
  public static final String OWN_HOST = "canary-own-host.internal";
  public static final String FAIL = "FAIL_UPSTREAM";
  private final String id;
  private final HttpServer server;
  private final AiProvider delegate;

  /** The Responses shape: OpenAI, DeepSeek and Grok. */
  public static AdapterLoopbackProvider responses() throws IOException {
    return new AdapterLoopbackProvider("canary-responses", "/v1/responses",
      Map.of("status", "completed", "output",
        List.of(Map.of("type", "message", "role", "assistant", "content",
          List.of(Map.of("type", "output_text", "text", RulesFieldsFor.json(RULES)))))),
      address -> new OpenAiProvider(address, Duration.ofSeconds(5), "canary-model"));
  }

  /** The Chat Completions shape: Kimi, Mistral, Groq, OpenRouter, Together, Fireworks, Cerebras and Z.ai. */
  public static AdapterLoopbackProvider chat() throws IOException {
    return new AdapterLoopbackProvider("canary-chat", HostedProviders.OPENROUTER.endpoint().getPath(),
      Map.of("choices",
        List.of(Map.of("finish_reason", "stop", "message",
          Map.of("role", "assistant", "content", RulesFieldsFor.json(RULES))))),
      address -> new ChatProvider(HostedProviders.OPENROUTER, address, Duration.ofSeconds(5), "canary-model"));
  }

  /** A server the operator added (ADR-0042 §4), reached under {@link #OWN_HOST}, which no log may name. */
  public static AdapterLoopbackProvider ownServerCanary() throws IOException {
    return new AdapterLoopbackProvider("canary-own", "/v1/chat/completions", Map.of("choices", List.of(
      Map.of("finish_reason", "stop", "message", Map.of("role", "assistant", "content", RulesFieldsFor.json(RULES))))),
      address -> {
        try {
          var server = OwnServer.read(4, OwnServerTest.settings("Canary",
            "https://" + OWN_HOST + ":" + address.getPort() + "/v1", "canary-model", "private", "user"));
          // Plain http with a key is allowed only to this machine's own name, so the test changes the scheme here.
          return new OwnServerProvider(9, new OwnServer(server.id(), server.identity(), server.name(),
            URI.create("http://" + OWN_HOST + ":" + address.getPort() + "/v1"), server.model(), server.network(), true),
            Duration.ofSeconds(5), host -> new java.net.InetAddress[]{ServerNetwork.literal("127.0.0.1")});
        } catch (OwnServer.Wrong wrong) {
          throw new IllegalStateException(wrong);
        }
      });
  }

  private AdapterLoopbackProvider(String id, String path, Map<String, Object> good, Function<URI, AiProvider> adapter)
    throws IOException {
    this.id = id;
    byte[] answered = AiJson.MAPPER.writeValueAsBytes(good);
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(path, exchange -> {
      String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
      boolean fail = body.contains(FAIL);
      byte[] answer = fail
        ? (body + exchange.getRequestHeaders().getFirst("Authorization")).getBytes(StandardCharsets.UTF_8)
        : answered;
      exchange.getResponseHeaders().add("Content-Type", "application/json");
      exchange.sendResponseHeaders(fail ? 400 : 200, answer.length);
      exchange.getResponseBody().write(answer);
      exchange.close();
    });
    server.start();
    delegate = adapter.apply(URI.create("http://127.0.0.1:" + server.getAddress().getPort() + path));
  }

  /** Where requests go as numbers, which is what an own server's request names over plain http. */
  public String address() {
    return "127.0.0.1:" + server.getAddress().getPort();
  }

  @Override
  public String id() {
    return id;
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
  public void close() throws Exception {
    ((AutoCloseable) delegate).close();
    server.stop(0);
  }
}
