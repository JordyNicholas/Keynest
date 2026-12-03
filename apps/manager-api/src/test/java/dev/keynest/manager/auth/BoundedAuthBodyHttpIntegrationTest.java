package dev.keynest.manager.auth;

import static org.assertj.core.api.Assertions.assertThat;

import dev.keynest.manager.http.ApiPaths;
import dev.keynest.manager.testing.TestAccounts;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

/** #405: sign-in and first-owner setup read bounded bodies with fixed error codes; success shapes are unchanged. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
  "spring.datasource.url=jdbc:h2:mem:bounded-auth-body;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
  "keynest.rate-limit.enabled=false"})
class BoundedAuthBodyHttpIntegrationTest {
  private static final String PASSWORD = "Synthetic bounded body passphrase!42";
  private static final List<String> MALFORMED = List.of("null", "", "[]", "\"text\"", "{", "{} {}", "{\"email\":1}",
    "{\"email\":{}}", "{\"email\":[]}", "{\"unexpected\":\"x\"}", "{\"email\":\"a\",\"email\":\"b\"}");
  private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

  @LocalServerPort
  int port;
  @Autowired
  TestAccounts accounts;

  private HttpRequest.Builder post(String path) {
    return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(20));
  }

  private HttpResponse<String> json(String path, String body) throws Exception {
    return client.send(
      post(path).header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build(),
      HttpResponse.BodyHandlers.ofString());
  }

  /** A body without Content-Length, sent with chunked transfer encoding. */
  private HttpResponse<String> chunked(String path, int bytes) throws Exception {
    byte[] chunk = new byte[16 * 1024];
    java.util.Arrays.fill(chunk, (byte) 'a');
    // ofByteArrays reports an unknown length, so the client sends Transfer-Encoding: chunked.
    var publisher = HttpRequest.BodyPublishers
      .ofByteArrays(java.util.stream.Stream.generate(() -> chunk).limit(bytes / chunk.length + 1).toList());
    return client.send(post(path).header("Content-Type", "application/json").POST(publisher).build(),
      HttpResponse.BodyHandlers.ofString());
  }

  @Test
  void signInKeepsItsSuccessAndGenericFailureContracts() throws Exception {
    var owner = accounts.register(UUID.randomUUID() + "@example.invalid", PASSWORD);
    var ok = json(ApiPaths.AUTH_LOGIN,
      "{\"email\":\"  " + owner.email().toUpperCase() + " \",\"password\":\"" + PASSWORD + "\"}");
    assertThat(ok.statusCode()).isEqualTo(200);
    assertThat(ok.body()).contains("\"token\"").contains("\"email\"");
    assertThat(ok.headers().firstValue("Cache-Control")).hasValue("no-store");
    for (String body : List.of("{}", "{\"email\":null,\"password\":null}", "{\"email\":\"" + owner.email() + "\"}",
      "{\"email\":\"" + owner.email() + "\",\"password\":\"wrong synthetic value\"}"))
      assertThat(json(ApiPaths.AUTH_LOGIN, body).statusCode()).as(body).isEqualTo(401);
  }

  @Test
  void signInRejectsMalformedBodiesWithItsOwnCode() throws Exception {
    for (String body : MALFORMED) {
      var response = json(ApiPaths.AUTH_LOGIN, body);
      assertThat(response.statusCode()).as(body).isEqualTo(400);
      assertThat(response.body()).as(body).isEqualTo("{\"code\":\"LOGIN_INVALID_REQUEST\"}");
    }
    var plain = client.send(post(ApiPaths.AUTH_LOGIN).header("Content-Type", "text/plain")
      .POST(HttpRequest.BodyPublishers.ofString("{}")).build(), HttpResponse.BodyHandlers.ofString());
    assertThat(plain.statusCode()).isEqualTo(400);
    assertThat(json(ApiPaths.AUTH_LOGIN + "?email=x", "{}").statusCode()).as("query keeps old behavior").isEqualTo(401);
    assertThat(json(ApiPaths.AUTH_LOGIN, "{\"email\":\"a@example.invalid\",\"password\":\"" + "p".repeat(32769) + "\"}")
      .statusCode()).isEqualTo(400);
  }

  @Test
  void setupRejectsMalformedBodiesWithItsOwnCode() throws Exception {
    for (String body : MALFORMED) {
      var response = json(ApiPaths.AUTH_BOOTSTRAP, body.replace("email", "token"));
      assertThat(response.statusCode()).as(body).isEqualTo(400);
      assertThat(response.body()).as(body).isEqualTo("{\"code\":\"BOOTSTRAP_INVALID_REQUEST\"}");
    }
  }

  @Test
  void oversizedBodiesAreRefusedBeforeParsing() throws Exception {
    for (String path : List.of(ApiPaths.AUTH_LOGIN, ApiPaths.AUTH_BOOTSTRAP)) {
      String huge = "{\"password\":\"" + "x".repeat(AuthController.LOGIN_MAX_BYTES) + "\"}";
      var declared = json(path, huge);
      assertThat(declared.statusCode()).as(path).isEqualTo(413);
      assertThat(declared.body()).isEqualTo("{\"code\":\"REQUEST_TOO_LARGE\"}");
      // Above the limit but below Tomcat's 2 MiB swallow size, so the server answers instead of resetting.
      var streamed = chunked(path, 1024 * 1024);
      assertThat(streamed.statusCode()).as(path).isEqualTo(413);
      assertThat(streamed.body()).isEqualTo("{\"code\":\"REQUEST_TOO_LARGE\"}");
    }
    assertThat(BootstrapController.MAX_BYTES).isEqualTo(AuthController.LOGIN_MAX_BYTES);
  }
}
