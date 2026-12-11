package dev.keynest.manager.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.keynest.manager.auth.csrf.BrowserCsrfState;
import dev.keynest.manager.http.ApiPaths;
import dev.keynest.manager.security.PasswordHashingService;
import dev.keynest.manager.testing.TestAccounts;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.web.server.ResponseStatusException;

/**
 * #481: the Web's sign-in (#467, #477) reads a non-JSON 502, 503 or 504 as a proxy answering for a starting API and
 * waits for it, possibly sending the sign-in once more. The API's own 503 must therefore stay a JSON object on a real
 * servlet container, so the Web keeps treating it as "busy" (or unavailable) and never resends it.
 *
 * <p>
 * Covers the bearer {@code POST /api/v1/auth/login} refused by password-hashing capacity (rendered by Boot's error
 * handling), the browser login refused the same way and a failed browser bootstrap (both written by
 * {@link BrowserLifecycleFilter}). Each is sent with the Accept header Angular's {@code HttpClient} uses and with the
 * wildcard a plain fetch sends.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
  "keynest.browser-session.enabled=true", "keynest.browser-session.origin=" + SignInBusyJsonHttpIntegrationTest.ORIGIN})
class SignInBusyJsonHttpIntegrationTest {
  static final String ORIGIN = "https://keynest.example";
  /** What Angular's HttpClient sends for a JSON request; the Web's sign-in uses it in both session modes. */
  private static final String ANGULAR_ACCEPT = "application/json, text/plain, */*";
  private static final String PASSWORD = "Synthetic account password!42";
  private static final ObjectMapper JSON = new ObjectMapper();

  @Value("${local.server.port}")
  int port;
  @Autowired
  TestAccounts accounts;
  @MockitoSpyBean
  PasswordHashingService hashing;
  @MockitoSpyBean
  BrowserCsrfState csrfState;

  private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
    .followRedirects(HttpClient.Redirect.NEVER).build();

  /** The exact refusal {@link PasswordHashingService} raises when its shared budget is full. */
  private void passwordWorkIsBusy() {
    var busy = new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, PasswordHashingService.BUSY_REASON);
    assertThat(PasswordHashingService.isBusy(busy)).isTrue();
    doThrow(busy).when(hashing).verify(any(), anyString(), anyString());
  }

  private HttpResponse<String> post(String path, String body, String accept, String... headers) throws Exception {
    var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(10))
      .header("Content-Type", "application/json").header("Accept", accept);
    if (headers.length > 0)
      request.headers(headers);
    return client.send(request.POST(HttpRequest.BodyPublishers.ofString(body)).build(),
      HttpResponse.BodyHandlers.ofString());
  }

  private static String credentials(String email) {
    return JSON.createObjectNode().put("email", email).put("password", PASSWORD).toString();
  }

  /** Status 503 with a JSON object body, which is what the Web's {@code apiStarting} relies on. */
  private static JsonNode assertJson503(HttpResponse<String> response) throws Exception {
    assertThat(response.statusCode()).isEqualTo(503);
    String type = response.headers().firstValue("Content-Type").orElseThrow();
    assertThat(MediaType.parseMediaType(type).isCompatibleWith(MediaType.APPLICATION_JSON)).as(type).isTrue();
    JsonNode body = JSON.readTree(response.body());
    assertThat(body.isObject()).as(response.body()).isTrue();
    return body;
  }

  @ParameterizedTest
  @ValueSource(strings = {ANGULAR_ACCEPT, "*/*"})
  void bearerLoginRefusedByBusyPasswordWorkAnswersJson(String accept) throws Exception {
    String email = "busy-" + UUID.randomUUID() + "@example.invalid";
    accounts.register(email, PASSWORD);
    passwordWorkIsBusy();
    var body = assertJson503(post(ApiPaths.AUTH_LOGIN, credentials(email), accept));
    assertThat(body.path("status").asInt()).isEqualTo(503);
  }

  @ParameterizedTest
  @ValueSource(strings = {ANGULAR_ACCEPT, "*/*"})
  void browserLoginRefusedByBusyPasswordWorkAnswersJson(String accept) throws Exception {
    String email = "busy-browser-" + UUID.randomUUID() + "@example.invalid";
    accounts.register(email, PASSWORD);
    var boot = post(ApiPaths.BROWSER_BOOTSTRAP, "{}", accept, "Origin", ORIGIN, "X-Keynest-Browser", "1");
    assertThat(boot.statusCode()).as(boot.body()).isEqualTo(200);
    String cookie = boot.headers().allValues("Set-Cookie").stream()
      .filter(value -> value.startsWith(BrowserCredentialParser.BOOTSTRAP_COOKIE + "=")).findFirst().orElseThrow()
      .split(";", 2)[0];
    String csrf = JSON.readTree(boot.body()).path("csrf").asText();
    passwordWorkIsBusy();
    var body = assertJson503(post(ApiPaths.BROWSER_LOGIN, credentials(email), accept, "Origin", ORIGIN,
      "X-Keynest-Browser", "1", "Cookie", cookie, BrowserCsrfComponents.HEADER, csrf));
    assertThat(body.path("error").isTextual()).as(body.toString()).isTrue();
  }

  @ParameterizedTest
  @ValueSource(strings = {ANGULAR_ACCEPT, "*/*"})
  void failedBrowserBootstrapAnswersJson(String accept) throws Exception {
    doThrow(new IllegalStateException("synthetic bootstrap failure")).when(csrfState).admitBootstrap(anyString(), any(),
      any());
    var body = assertJson503(
      post(ApiPaths.BROWSER_BOOTSTRAP, "{}", accept, "Origin", ORIGIN, "X-Keynest-Browser", "1"));
    assertThat(body.path("error").isTextual()).as(body.toString()).isTrue();
    assertThat(body.toString()).doesNotContain("synthetic");
  }
}
