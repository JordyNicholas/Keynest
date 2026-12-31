package dev.keynest.manager.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import dev.keynest.policy.PasswordPolicy;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** ADR-0042 §4: a server of the operator's own, against a loopback server and answers in place of DNS. */
class OwnServerProviderTest {
  private static final String KEY = "synthetic-own-server-key";
  private static final String RULES = "minlength: 10; required: digit;";

  private record Seen(String path, String host, String authorization, String body) {
  }

  @FunctionalInterface
  private interface Handler {
    void handle(HttpExchange exchange) throws Exception;
  }

  private final List<Seen> seen = new CopyOnWriteArrayList<>();
  private final AtomicInteger lookups = new AtomicInteger();
  private HttpServer server;
  private Handler handler = exchange -> respond(exchange, 200, answer(RulesFieldsFor.json(RULES)));

  @BeforeEach
  void start() throws Exception {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    listen(server);
  }

  @AfterEach
  void stop() {
    server.stop(0);
  }

  private void listen(HttpServer listening) {
    listening.createContext("/", exchange -> {
      var headers = exchange.getRequestHeaders();
      seen.add(new Seen(exchange.getRequestMethod() + " " + exchange.getRequestURI(), headers.getFirst("Host"),
        headers.getFirst("Authorization"),
        new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
      try {
        handler.handle(exchange);
      } catch (Exception ignored) {
        exchange.close();
      }
    });
    listening.start();
  }

  private static void respond(HttpExchange exchange, int status, String body) throws IOException {
    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
    exchange.sendResponseHeaders(status, bytes.length);
    exchange.getResponseBody().write(bytes);
    exchange.close();
  }

  private static String answer(String content) throws IOException {
    return AiJson.MAPPER.writeValueAsString(Map.of("id", "chatcmpl-1", "object", "chat.completion", "choices", List
      .of(Map.of("index", 0, "finish_reason", "stop", "message", Map.of("role", "assistant", "content", content)))));
  }

  private int port() {
    return server.getAddress().getPort();
  }

  private OwnServerProvider provider(String url, String network, String key, String... addresses) throws Exception {
    return provider(url, network, key, Duration.ofSeconds(3), host -> {
      lookups.incrementAndGet();
      var found = new InetAddress[addresses.length];
      for (int i = 0; i < found.length; i++)
        found[i] = ServerNetwork.literal(addresses[i]);
      return found;
    });
  }

  private static OwnServerProvider provider(String url, String network, String key, Duration timeout,
    OwnServerProvider.Lookup lookup) throws Exception {
    return new OwnServerProvider(0, OwnServer.read(0, OwnServerTest.settings("Home", url, "qwen3:8b", network, key)),
      timeout, lookup);
  }

  private String named() {
    return "http://ollama.internal:" + port() + "/v1";
  }

  @Test
  void sendsToTheCheckedAddressWithTheSchemaInBothPlacesAndNoKey() throws Exception {
    try (var provider = provider(named(), "private", "none", "127.0.0.1")) {
      var fields = provider.suggestRules("At least 10 characters, one digit.", ProviderCredential.none());
      assertThat(fields.minLength()).isEqualTo(10);
      assertThat(provider.needsKey()).isFalse();
      assertThat(provider.ownServer()).isEqualTo("private");
      assertThat(provider.tried()).isFalse();
      assertThat(provider.notice()).isNull();
    }
    Seen request = seen.getFirst();
    assertThat(request.path()).isEqualTo("POST /v1/chat/completions");
    assertThat(request.host()).isEqualTo("127.0.0.1:" + port());
    assertThat(request.authorization()).isNull();
    var body = AiJson.MAPPER.readTree(request.body());
    assertThat(body.fieldNames()).toIterable().containsExactlyInAnyOrder("model", "stream", "max_tokens", "messages",
      "response_format");
    assertThat(body.get("model").textValue()).isEqualTo("qwen3:8b");
    assertThat(body.get("stream").booleanValue()).isFalse();
    assertThat(body.get("max_tokens").intValue()).isEqualTo(2048);
    assertThat(body.at("/response_format/json_schema/schema"))
      .isEqualTo(AiJson.MAPPER.valueToTree(RulesFields.schema()));
    String instructions = body.at("/messages/0/content").textValue();
    assertThat(instructions).startsWith(OpenAiProvider.RULES_INSTRUCTIONS);
    assertThat(AiJson.MAPPER.readTree(instructions.substring(instructions.lastIndexOf("nothing else:\n") + 14)))
      .isEqualTo(AiJson.MAPPER.valueToTree(RulesFields.schema()));
    assertThat(body.at("/messages/1/content").textValue())
      .isEqualTo("<<<KEYNEST_DATA\nAt least 10 characters, one digit.\nKEYNEST_DATA>>>");
  }

  @Test
  void explainsAndSendsAKeyOnlyToThisMachine() throws Exception {
    handler = exchange -> respond(exchange, 200, answer("{\"explanation\":\"Policy explanation.\"}"));
    try (var provider = provider("http://localhost:" + port() + "/v1", "private", "user", "127.0.0.1");
      var credential = new ProviderCredential(KEY)) {
      assertThat(provider.explain(PolicyFacts.from(PasswordPolicy.defaultPolicy()), credential))
        .isEqualTo("Policy explanation.");
      assertThat(seen.getFirst().authorization()).isEqualTo("Bearer " + KEY);
      assertThat(seen.getFirst().body()).doesNotContain(KEY);
      assertThat(provider.check(credential)).isEqualTo(AiProvider.KeyCheck.UNKNOWN);
      assertThat(seen).hasSize(1);
    }
    // A hosts file or DNS answer that puts "localhost" elsewhere: the key stays here.
    try (var moved = provider("http://localhost:" + port() + "/v1", "private", "user", "10.0.0.5")) {
      refuses(moved, new ProviderCredential(KEY), "AI_UNAVAILABLE");
      assertThatThrownBy(moved::destination).hasMessage("AI_UNAVAILABLE");
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"169.254.169.254", "8.8.8.8", "100.100.100.200", "0.0.0.0", "fd00:ec2::254", "fe80::1"})
  void refusesTheWholeAnswerWhenOneAddressIsWrong(String wrong) throws Exception {
    for (String[] found : new String[][]{{wrong}, {"127.0.0.1", wrong}, {wrong, "127.0.0.1"}})
      try (var provider = provider(named(), "private", "none", found)) {
        refuses(provider, ProviderCredential.none(), "AI_UNAVAILABLE");
      }
    assertThat(seen).isEmpty();
  }

  @Test
  void aPublicServerThatPointsInsideIsRefused() throws Exception {
    for (String inside : List.of("127.0.0.1", "10.0.0.1", "168.63.129.16", "::1"))
      try (var provider = provider("https://models.example/v1", "public", "user", inside)) {
        refuses(provider, new ProviderCredential(KEY), "AI_UNAVAILABLE");
      }
    try (var provider = provider("https://models.example/v1", "public", "user", "8.8.8.8")) {
      assertThat(provider.destination()).hasToString("https://models.example:443/v1/chat/completions");
      assertThat(provider.ownServer()).isEqualTo("public");
    }
  }

  @Test
  void looksTheNameUpAgainForEveryAttemptAndEveryRequest() throws Exception {
    handler = exchange -> respond(exchange, seen.size() == 1 ? 503 : 200, answer(RulesFieldsFor.json(RULES)));
    var addresses = new String[]{"127.0.0.1", "127.0.0.1", "169.254.169.254"};
    try (var provider = provider(named(), "private", "none", Duration.ofSeconds(10),
      host -> new InetAddress[]{ServerNetwork.literal(addresses[lookups.getAndIncrement()])})) {
      assertThat(provider.suggestRules("text", ProviderCredential.none()).minLength()).isEqualTo(10);
      assertThat(lookups).hasValue(2);
      refuses(provider, ProviderCredential.none(), "AI_UNAVAILABLE");
    }
    assertThat(seen).hasSize(2);
  }

  @Test
  void writesAnIpv6AddressInBracketsWithoutItsZone() throws Exception {
    try (var provider = provider(named(), "private", "none", "fd12::5")) {
      assertThat(provider.destination().getHost()).isEqualTo("[fd12:0:0:0:0:0:0:5]");
    }
  }

  @Test
  void aNameThatCannotBeLookedUpIsUnavailable() throws Exception {
    try (var unknown = provider(named(), "private", "none", Duration.ofSeconds(3), host -> {
      throw new UnknownHostException(host);
    }); var none = provider(named(), "private", "none")) {
      refuses(unknown, ProviderCredential.none(), "AI_UNAVAILABLE");
      refuses(none, ProviderCredential.none(), "AI_UNAVAILABLE");
    }
  }

  @Test
  void aLookupThatHangsIsGivenUpWithinTheRequestsTime() throws Exception {
    var release = new java.util.concurrent.CountDownLatch(1);
    try (var provider = provider(named(), "private", "none", Duration.ofMillis(300), host -> {
      try {
        release.await();
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
      }
      return new InetAddress[]{ServerNetwork.literal("127.0.0.1")};
    })) {
      long started = System.nanoTime();
      refuses(provider, ProviderCredential.none(), "AI_UNAVAILABLE");
      assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(3));
    } finally {
      release.countDown();
    }
    assertThat(seen).isEmpty();
  }

  @Test
  void neverFollowsARedirect() throws Exception {
    handler = exchange -> {
      exchange.getResponseHeaders().add("Location", "http://127.0.0.1:" + port() + "/elsewhere");
      respond(exchange, 307, "");
    };
    try (var provider = provider(named(), "private", "none", "127.0.0.1")) {
      refuses(provider, ProviderCredential.none(), "AI_UNAVAILABLE");
    }
    assertThat(seen).hasSize(1);
  }

  /** What servers that ignore the schema send back: Keynest repairs nothing. */
  @ParameterizedTest
  @ValueSource(strings = {"```json\n{\"found\":false}\n```", "Sure! Here are the rules.", "{\"found\":true}", "[]", "",
    "{\"minlength\": 8}"})
  void refusesAnAnswerThatIsNotExactlyTheFields(String content) throws Exception {
    handler = exchange -> respond(exchange, 200, answer(content));
    try (var provider = provider(named(), "private", "none", "127.0.0.1")) {
      refuses(provider, ProviderCredential.none(), "AI_INVALID_OUTPUT");
    }
  }

  @Test
  void anOversizedAnswerASlowOneAndARefusalAreFixedFailures() throws Exception {
    try (var provider = provider(named(), "private", "none", "127.0.0.1")) {
      handler = exchange -> respond(exchange, 200, "x".repeat(AiTransport.MAX_ANSWER_BYTES + 1));
      refuses(provider, ProviderCredential.none(), "AI_INVALID_OUTPUT");
      // Without a key there is none to refuse, so the user isn't told to change it.
      handler = exchange -> respond(exchange, 401, "{}");
      refuses(provider, ProviderCredential.none(), "AI_UNAVAILABLE");
      handler = exchange -> respond(exchange, 404, "{\"error\":\"model not found\"}");
      refuses(provider, ProviderCredential.none(), "AI_UNAVAILABLE");
    }
    try (var keyed = provider("http://localhost:" + port(), "private", "user", "127.0.0.1")) {
      handler = exchange -> respond(exchange, 401, KEY);
      refuses(keyed, new ProviderCredential(KEY), "AI_PROVIDER_AUTH_FAILED");
      handler = exchange -> respond(exchange, 200, answer(KEY));
      refuses(keyed, new ProviderCredential(KEY), "AI_INVALID_OUTPUT");
    }
    try (var slow = provider(named(), "private", "none", Duration.ofMillis(300),
      host -> new InetAddress[]{ServerNetwork.literal("127.0.0.1")})) {
      handler = exchange -> Thread.sleep(1000);
      refuses(slow, ProviderCredential.none(), "AI_TIMEOUT");
    }
  }

  @Test
  void aMinuteIsTheLongestAnyRequestMayTake() {
    assertThat(OwnServerProvider.TIMEOUT).isEqualTo(Duration.ofSeconds(60));
    assertThatThrownBy(() -> AiTransport.forOwnServer(Duration.ofSeconds(61)))
      .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new AiTransport(Duration.ofSeconds(16))).isInstanceOf(IllegalArgumentException.class);
  }

  /** The certificate must match the configured name, and come from an authority Java trusts, before anything is sent. */
  @Test
  void sendsNothingToAServerWhoseCertificateDoesNotMatch(@TempDir Path folder) throws Exception {
    Path store = folder.resolve("server.p12");
    var keytool = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
      "-genkeypair", "-alias", "server", "-keyalg", "EC", "-dname", "CN=localhost", "-ext", "SAN=dns:localhost",
      "-validity", "2", "-storetype", "PKCS12", "-keystore", store.toString(), "-storepass", "changeit")
      .redirectErrorStream(true).redirectOutput(folder.resolve("keytool.log").toFile()).start();
    assertThat(keytool.waitFor(60, TimeUnit.SECONDS)).isTrue();
    var keys = KeyStore.getInstance("PKCS12");
    try (var in = Files.newInputStream(store)) {
      keys.load(in, "changeit".toCharArray());
    }
    var own = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
    own.init(keys, "changeit".toCharArray());
    var trusted = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
    trusted.init(keys);
    var trusting = SSLContext.getInstance("TLS");
    trusting.init(own.getKeyManagers(), trusted.getTrustManagers(), null);
    var https = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    https.setHttpsConfigurator(new HttpsConfigurator(trusting));
    listen(https);
    SSLContext before = SSLContext.getDefault();
    try {
      int port = https.getAddress().getPort();
      try (var untrusted = provider("https://localhost:" + port + "/v1", "private", "user", "127.0.0.1")) {
        refuses(untrusted, new ProviderCredential(KEY), "AI_UNAVAILABLE");
      }
      SSLContext.setDefault(trusting);
      try (var otherName = provider("https://127.0.0.1:" + port + "/v1", "private", "user", "127.0.0.1")) {
        refuses(otherName, new ProviderCredential(KEY), "AI_UNAVAILABLE");
      }
      assertThat(seen).isEmpty();
      try (var right = provider("https://localhost:" + port + "/v1", "private", "user", "127.0.0.1");
        var credential = new ProviderCredential(KEY)) {
        assertThat(right.suggestRules("text", credential).minLength()).isEqualTo(10);
      }
      assertThat(seen).singleElement().satisfies(request -> {
        assertThat(request.authorization()).isEqualTo("Bearer " + KEY);
        assertThat(request.host()).isEqualTo("localhost:" + port);
      });
    } finally {
      SSLContext.setDefault(before);
      https.stop(0);
    }
  }

  private static void refuses(OwnServerProvider provider, ProviderCredential credential, String code) {
    assertThatThrownBy(() -> provider.suggestRules("At least 10 characters.", credential)).hasMessage(code)
      .hasNoCause();
  }
}
