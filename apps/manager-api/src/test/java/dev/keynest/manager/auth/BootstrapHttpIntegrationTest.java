package dev.keynest.manager.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.keynest.manager.http.ApiPaths;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

/** ADR-0023 over HTTP on an isolated empty database: status, wrong token, creation, sign-in and closure. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "spring.datasource.url=jdbc:h2:mem:bootstrap-http;MODE=PostgreSQL;DB_CLOSE_DELAY=-1")
class BootstrapHttpIntegrationTest {
  private static final AtomicReference<String> TOKEN = new AtomicReference<>();
  private static final String PASSWORD = "Synthetic first owner passphrase!42";
  private static final ObjectMapper JSON = new ObjectMapper();
  private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

  @LocalServerPort
  int port;

  @TestConfiguration
  static class CapturedToken {
    @Bean
    @Primary
    BootstrapTokenAnnouncer capturingAnnouncer() {
      return (token, minutes) -> TOKEN.set(token);
    }
  }

  @Test
  void firstOwnerIsCreatedOnceWithTheAnnouncedTokenAndCanSignIn() throws Exception {
    assertThat(get().body()).isEqualTo("{\"open\":true}");
    var wrong = post("A".repeat(43), "owner@example.invalid", PASSWORD);
    assertThat(wrong.statusCode()).isEqualTo(403);
    assertThat(wrong.body()).isEqualTo("{\"code\":\"BOOTSTRAP_TOKEN_INVALID\"}");
    var created = post(TOKEN.get(), "Owner@Example.invalid", PASSWORD);
    assertThat(created.statusCode()).isEqualTo(201);
    assertThat(created.headers().firstValue("Cache-Control").orElseThrow()).contains("no-store");
    assertThat(created.body()).doesNotContain(TOKEN.get()).doesNotContain(PASSWORD);
    assertThat(get().body()).isEqualTo("{\"open\":false}");
    var again = post(TOKEN.get(), "other@example.invalid", PASSWORD);
    assertThat(again.statusCode()).isEqualTo(410);
    assertThat(again.body()).isEqualTo("{\"code\":\"BOOTSTRAP_CLOSED\"}");
    String login = JSON.createObjectNode().put("email", "owner@example.invalid").put("password", PASSWORD).toString();
    var session = send(HttpRequest.newBuilder(uri(ApiPaths.AUTH_LOGIN)).header("Content-Type", "application/json")
      .POST(HttpRequest.BodyPublishers.ofString(login)));
    assertThat(session.statusCode()).isEqualTo(200);
    assertThat(JSON.readTree(session.body()).path("email").asText()).isEqualTo("owner@example.invalid");
  }

  private HttpResponse<String> get() throws Exception {
    return send(HttpRequest.newBuilder(uri(ApiPaths.AUTH_BOOTSTRAP)).GET());
  }

  private HttpResponse<String> post(String token, String email, String password) throws Exception {
    String body = JSON.createObjectNode().put("token", token).put("email", email).put("password", password).toString();
    return send(HttpRequest.newBuilder(uri(ApiPaths.AUTH_BOOTSTRAP)).header("Content-Type", "application/json")
      .POST(HttpRequest.BodyPublishers.ofString(body)));
  }

  private HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
    return client.send(request.timeout(Duration.ofSeconds(10)).build(), HttpResponse.BodyHandlers.ofString());
  }

  private URI uri(String path) {
    return URI.create("http://127.0.0.1:" + port + path);
  }
}
