package dev.keynest.manager.ai;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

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
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

/** ADR-0041 §4: the check of a key before it is saved, for every adapter, against a loopback mock server. */
class AiKeyCheckTest {
  private static final String MODEL = "test-model";
  /** Where each provider's key is checked: the model's details, or a list or key address that needs the key. */
  private static final Map<String, String> ADDRESS = Map.ofEntries(Map.entry("gemini", "/v1beta/models/" + MODEL),
    Map.entry("openai", "/v1/models/" + MODEL), Map.entry("anthropic", "/v1/models/" + MODEL),
    Map.entry("deepseek", "/models"), Map.entry("kimi", "/v1/models"), Map.entry("mistral", "/v1/models"),
    Map.entry("groq", "/openai/v1/models"), Map.entry("openrouter", "/api/v1/key"), Map.entry("xai", "/v1/models"),
    Map.entry("together", "/v1/models"), Map.entry("fireworks", "/v1/accounts/fireworks/models"),
    Map.entry("cerebras", "/v1/models"));

  private record Seen(String method, String uri, String googleKey, String anthropicKey, String authorization,
    String contentType, int body) {
  }

  @FunctionalInterface
  private interface Handler {
    void handle(HttpExchange exchange) throws Exception;
  }

  private final List<Seen> seen = new CopyOnWriteArrayList<>();
  private HttpServer server;
  private Handler handler;

  @BeforeEach
  void start() throws Exception {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    handler = exchange -> respond(exchange, 200, "{}");
    server.createContext("/", exchange -> {
      var headers = exchange.getRequestHeaders();
      seen.add(new Seen(exchange.getRequestMethod(), exchange.getRequestURI().toString(),
        headers.getFirst("x-goog-api-key"), headers.getFirst("x-api-key"), headers.getFirst("Authorization"),
        headers.getFirst("Content-Type"), exchange.getRequestBody().readAllBytes().length));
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

  @ParameterizedTest
  @ValueSource(strings = {"gemini", "openai", "anthropic", "deepseek", "kimi", "mistral", "groq", "openrouter", "xai",
    "together", "fireworks", "cerebras"})
  void asksOnlyForTheModelsDetailsWithTheKeyInItsHeaderAndNoBody(String id) throws Exception {
    assertThat(check(id, Duration.ofSeconds(2))).isEqualTo(AiProvider.KeyCheck.ACCEPTED);
    assertThat(seen).containsExactly(new Seen("GET", ADDRESS.get(id), id.equals("gemini") ? AiCoreTest.KEY : null,
      id.equals("anthropic") ? AiCoreTest.KEY : null,
      id.equals("gemini") || id.equals("anthropic") ? null : "Bearer " + AiCoreTest.KEY, null, 0));
  }

  @ParameterizedTest
  @CsvSource({"gemini,200,ACCEPTED", "gemini,401,REFUSED", "gemini,403,REFUSED", "gemini,400,UNKNOWN",
    "gemini,404,UNKNOWN", "gemini,429,UNKNOWN", "gemini,500,UNKNOWN", "gemini,502,UNKNOWN", "gemini,503,UNKNOWN",
    "gemini,204,UNKNOWN", "openai,200,ACCEPTED", "openai,401,REFUSED", "openai,403,UNKNOWN", "openai,400,UNKNOWN",
    "openai,404,UNKNOWN", "openai,429,UNKNOWN", "openai,500,UNKNOWN", "openai,502,UNKNOWN", "openai,503,UNKNOWN",
    "anthropic,200,ACCEPTED", "anthropic,401,REFUSED", "anthropic,403,UNKNOWN", "anthropic,400,UNKNOWN",
    "anthropic,404,UNKNOWN", "anthropic,429,UNKNOWN", "anthropic,500,UNKNOWN", "anthropic,529,UNKNOWN",
    "deepseek,200,ACCEPTED", "deepseek,401,REFUSED", "deepseek,402,UNKNOWN", "kimi,200,ACCEPTED", "kimi,401,REFUSED",
    "kimi,403,UNKNOWN", "mistral,200,ACCEPTED", "mistral,401,REFUSED", "groq,200,ACCEPTED", "groq,401,REFUSED",
    "openrouter,200,ACCEPTED", "openrouter,401,REFUSED", "openrouter,500,UNKNOWN", "xai,200,ACCEPTED",
    "xai,401,REFUSED", "xai,400,REFUSED", "xai,403,UNKNOWN", "together,200,ACCEPTED", "together,401,REFUSED",
    "fireworks,200,ACCEPTED", "fireworks,401,REFUSED", "fireworks,412,UNKNOWN", "cerebras,200,ACCEPTED",
    "cerebras,401,REFUSED"})
  void readsEachAnswerOnceAsTheDesignSays(String id, int status, AiProvider.KeyCheck expected) throws Exception {
    handler = exchange -> respond(exchange, status, status == 204 ? "" : "{\"echo\":\"" + AiCoreTest.KEY + "\"}");
    assertThat(check(id, Duration.ofSeconds(2))).isEqualTo(expected);
    assertThat(seen).as("never sent again").hasSize(1);
  }

  @ParameterizedTest
  @CsvSource({"gemini,REFUSED", "openai,UNKNOWN", "anthropic,UNKNOWN"})
  void onlyGooglesOwnInvalidKeyReasonMakesA400ARefusal(String id, AiProvider.KeyCheck expected) throws Exception {
    handler = exchange -> respond(exchange, 400,
      "{\"error\":{\"code\":400,\"status\":\"INVALID_ARGUMENT\",\"details\":[{\"reason\":\"API_KEY_INVALID\"}]}}");
    assertThat(check(id, Duration.ofSeconds(2))).isEqualTo(expected);
  }

  @ParameterizedTest
  @ValueSource(strings = {"gemini", "openai", "anthropic", "deepseek", "kimi", "mistral", "groq", "openrouter", "xai",
    "together", "fireworks", "cerebras"})
  void neverFollowsARedirect(String id) throws Exception {
    handler = exchange -> {
      if (exchange.getRequestURI().getPath().equals("/leak")) {
        respond(exchange, 200, "{}");
        return;
      }
      exchange.getResponseHeaders().add("Location", "/leak");
      respond(exchange, 302, "");
    };
    assertThat(check(id, Duration.ofSeconds(2))).isEqualTo(AiProvider.KeyCheck.UNKNOWN);
    assertThat(seen).hasSize(1);
  }

  @ParameterizedTest
  @ValueSource(strings = {"gemini", "openai", "anthropic", "deepseek", "kimi", "mistral", "groq", "openrouter", "xai",
    "together", "fireworks", "cerebras"})
  void anAnswerThatNeverComesOrIsTooLargeSettlesNothing(String id) throws Exception {
    var release = new CountDownLatch(1);
    handler = exchange -> {
      release.await(5, TimeUnit.SECONDS);
      exchange.close();
    };
    long started = System.nanoTime();
    assertThat(check(id, Duration.ofMillis(300))).isEqualTo(AiProvider.KeyCheck.UNKNOWN);
    assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(4));
    release.countDown();
    handler = exchange -> respond(exchange, 401, "x".repeat(2_000_000));
    assertThat(check(id, Duration.ofSeconds(2)))
      .isEqualTo(id.equals("gemini") ? AiProvider.KeyCheck.UNKNOWN : AiProvider.KeyCheck.REFUSED);
    // A long list of models is no reason to doubt the key where only the status is read.
    handler = exchange -> respond(exchange, 200, "x".repeat(2_000_000));
    assertThat(check(id, Duration.ofSeconds(2)))
      .isEqualTo(id.equals("gemini") ? AiProvider.KeyCheck.UNKNOWN : AiProvider.KeyCheck.ACCEPTED);
    server.stop(0);
    assertThat(check(id, Duration.ofSeconds(1))).as("no server").isEqualTo(AiProvider.KeyCheck.UNKNOWN);
  }

  @ParameterizedTest
  @ValueSource(strings = {"gemini", "openai", "anthropic", "deepseek", "kimi", "mistral", "groq", "openrouter", "xai",
    "together", "fireworks", "cerebras"})
  void usesNoProxy(String id) throws Exception {
    var asked = new AtomicBoolean();
    int port = server.getAddress().getPort();
    ProxySelector before = ProxySelector.getDefault();
    ProxySelector.setDefault(new ProxySelector() {
      @Override
      public List<Proxy> select(URI uri) {
        // The selector is JVM-wide: another test's database pool may be reconnecting, so count only this server.
        if (uri.getPort() == port)
          asked.set(true);
        return List.of(Proxy.NO_PROXY);
      }

      @Override
      public void connectFailed(URI uri, SocketAddress address, IOException failure) {
      }
    });
    try {
      assertThat(check(id, Duration.ofSeconds(2))).isEqualTo(AiProvider.KeyCheck.ACCEPTED);
    } finally {
      ProxySelector.setDefault(before);
    }
    assertThat(asked).isFalse();
  }

  /** Z.ai documents no address that only reads and needs the key, so a key for it is saved unchecked. */
  @Test
  void asksZaiNothingAndSaysTheKeyIsUnchecked() {
    assertThat(check("zai", Duration.ofSeconds(2))).isEqualTo(AiProvider.KeyCheck.UNKNOWN);
    assertThat(seen).isEmpty();
  }

  private AiProvider.KeyCheck check(String id, Duration timeout) {
    String base = "http://127.0.0.1:" + server.getAddress().getPort();
    try (var credential = new ProviderCredential(AiCoreTest.KEY)) {
      for (var entry : ChatProviderTest.ENTRIES) {
        if (entry.about().id().equals(id)) {
          try (var provider = new ChatProvider(entry, URI.create(base + entry.endpoint().getPath()), timeout, MODEL)) {
            return provider.check(credential);
          }
        }
      }
      if (id.equals("deepseek")) {
        try (var provider = new OpenAiProvider(HostedProviders.DEEPSEEK, URI.create(base + "/responses"), timeout,
          MODEL)) {
          return provider.check(credential);
        }
      }
      if (id.equals("xai")) {
        try (
          var provider = new OpenAiProvider(HostedProviders.XAI, URI.create(base + "/v1/responses"), timeout, MODEL)) {
          return provider.check(credential);
        }
      }
      if (id.equals("gemini")) {
        try (var provider = new GeminiProvider(URI.create(base + "/v1beta/models/" + MODEL + ":generateContent"),
          timeout, MODEL)) {
          return provider.check(credential);
        }
      }
      if (id.equals("anthropic")) {
        try (var provider = new AnthropicProvider(URI.create(base + "/v1/messages"), timeout, MODEL)) {
          return provider.check(credential);
        }
      }
      try (var provider = new OpenAiProvider(URI.create(base + "/v1/responses"), timeout, MODEL)) {
        return provider.check(credential);
      }
    }
  }

  private static void respond(HttpExchange exchange, int status, String body) throws IOException {
    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
    exchange.getResponseHeaders().add("Content-Type", "application/json");
    exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
    if (bytes.length > 0)
      exchange.getResponseBody().write(bytes);
    exchange.close();
  }
}
