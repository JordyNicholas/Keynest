package dev.keynest.manager.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.keynest.manager.http.ApiPaths;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;

/**
 * ADR-0023 evidence with the default log announcer: the token is logged exactly once and never again, and wrong
 * tokens are rate-limited per client without invalidating the real token.
 */
@ExtendWith(OutputCaptureExtension.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
  "spring.datasource.url=jdbc:h2:mem:bootstrap-log;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
  "keynest.rate-limit.enabled=true", "keynest.rate-limit.limit=3", "keynest.rate-limit.trusted-proxies=127.0.0.1/32"})
class BootstrapLogAndRateLimitHttpIntegrationTest {
  private static final Pattern ANNOUNCEMENT = Pattern.compile("KEYNEST SETUP TOKEN: ([A-Za-z0-9_-]{43}) ");
  private static final String PASSWORD = "Synthetic first owner passphrase!42";
  private static final ObjectMapper JSON = new ObjectMapper();
  private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

  @LocalServerPort
  int port;

  @Test
  void tokenIsLoggedOnceAndWrongTokensAreRateLimitedWithoutInvalidatingIt(CapturedOutput output) throws Exception {
    Matcher announced = ANNOUNCEMENT.matcher(output.getAll());
    assertThat(announced.find()).isTrue();
    String token = announced.group(1);
    assertThat(announced.find()).isFalse();
    for (int i = 0; i < 3; i++)
      assertThat(post("B".repeat(43), "198.51.100.90").statusCode()).isEqualTo(403);
    assertThat(post("B".repeat(43), "198.51.100.90").statusCode()).isEqualTo(429);
    var created = post(token, "198.51.100.91");
    assertThat(created.statusCode()).isEqualTo(201);
    assertThat(created.body()).doesNotContain(token);
    assertThat(post(token, "198.51.100.92").statusCode()).isEqualTo(410);
    // Only the startup announcement contains the token; requests, responses and security events never log it.
    assertThat(output.getAll().split(Pattern.quote(token), -1)).hasSize(2);
  }

  private HttpResponse<String> post(String token, String forwarded) throws Exception {
    String body = JSON.createObjectNode().put("token", token).put("email", "owner@example.invalid")
      .put("password", PASSWORD).toString();
    return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + ApiPaths.AUTH_BOOTSTRAP))
      .timeout(Duration.ofSeconds(10)).header("Content-Type", "application/json").header("X-Forwarded-For", forwarded)
      .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
  }
}
