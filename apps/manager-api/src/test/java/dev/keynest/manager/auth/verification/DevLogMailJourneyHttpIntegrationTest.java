package dev.keynest.manager.auth.verification;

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
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;

/**
 * ADR-0023 §5 evidence: with the {@code dev} profile a new account can be created end to end without SMTP; the
 * activation link appears in the log and nowhere in HTTP responses.
 */
@ExtendWith(OutputCaptureExtension.class)
@ActiveProfiles("dev")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
  "spring.datasource.url=jdbc:h2:mem:dev-log-mail;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
  "keynest.rate-limit.enabled=false"})
class DevLogMailJourneyHttpIntegrationTest {
  private static final Pattern LINK = Pattern
    .compile("DEVELOPMENT MAIL for dev-owner@example\\.invalid \\(NEW_ACCOUNT\\): "
      + "http://localhost:4200/verify-email#purpose=NEW_ACCOUNT&token=([A-Za-z0-9_-]{43})");
  private static final String PASSWORD = "Synthetic development passphrase!42";
  private static final ObjectMapper JSON = new ObjectMapper();
  private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

  @LocalServerPort
  int port;
  @Autowired
  VerificationMail mail;

  @Test
  void signupActivatesThroughTheLoggedLinkAndSignInWorks(CapturedOutput output) throws Exception {
    assertThat(mail).isInstanceOf(LogVerificationMail.class);
    assertThat(output.getAll()).contains("DEVELOPMENT MAIL TRANSPORT ENABLED");
    var requested = post(ApiPaths.REGISTRATION_REQUEST,
      JSON.createObjectNode().put("email", "dev-owner@example.invalid").toString());
    assertThat(requested.statusCode()).isBetween(200, 299);
    Matcher link = LINK.matcher(output.getAll());
    boolean found = link.find();
    for (long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos(); !found
      && System.nanoTime() < deadline; found = link.find()) {
      Thread.sleep(100);
      link = LINK.matcher(output.getAll());
    }
    assertThat(found).as("activation link logged").isTrue();
    String token = link.group(1);
    assertThat(requested.body()).doesNotContain(token);
    var activated = post(ApiPaths.REGISTRATION_ACTIVATE,
      JSON.createObjectNode().put("token", token).put("newPassword", PASSWORD).toString());
    assertThat(activated.statusCode()).isBetween(200, 299);
    assertThat(activated.body()).doesNotContain(token);
    var login = post(ApiPaths.AUTH_LOGIN,
      JSON.createObjectNode().put("email", "dev-owner@example.invalid").put("password", PASSWORD).toString());
    assertThat(login.statusCode()).isEqualTo(200);
    assertThat(post(ApiPaths.REGISTRATION_ACTIVATE,
      JSON.createObjectNode().put("token", token).put("newPassword", PASSWORD).toString()).statusCode())
      .isGreaterThanOrEqualTo(400);
  }

  private HttpResponse<String> post(String path, String body) throws Exception {
    return client.send(
      HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(10))
        .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build(),
      HttpResponse.BodyHandlers.ofString());
  }
}
