package dev.keynest.manager.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.keynest.manager.http.ApiPaths;
import dev.keynest.manager.testing.TestAccounts;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

import static org.assertj.core.api.Assertions.assertThat;

/** #395: a network where the owner signed in keeps working while the account cools down for unknown networks. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
  "keynest.rate-limit.enabled=true", "keynest.rate-limit.limit=20", "keynest.rate-limit.trusted-proxies=127.0.0.1/32",
  "keynest.login-throttle.failure-limit=2", "keynest.login-throttle.cooldown-seconds=30"})
class LoginKnownClientHttpIntegrationTest {
  private static final String PASSWORD = "Synthetic account passphrase!42";
  private static final ObjectMapper JSON = new ObjectMapper();
  private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

  @Autowired
  TestAccounts accounts;
  @LocalServerPort
  int port;

  @Test
  void ownerNetworkStaysAdmittedWhileUnknownNetworksAreRefused() throws Exception {
    String email = "known-" + UUID.randomUUID() + "@example.invalid";
    accounts.register(email, PASSWORD);
    assertThat(login(email, PASSWORD, "192.0.2.60").statusCode()).isEqualTo(200);
    assertThat(login(email, "wrong synthetic password", "198.51.100.61").statusCode()).isEqualTo(401);
    assertThat(login(email, "wrong synthetic password", "198.51.100.62").statusCode()).isEqualTo(401);
    var refused = login(email, PASSWORD, "198.51.100.63");
    assertThat(refused.statusCode()).isEqualTo(429);
    assertThat(refused.body().contains(email) || refused.body().contains(PASSWORD)).isFalse();
    assertThat(login(email, PASSWORD, "192.0.2.60").statusCode()).isEqualTo(200);
    assertThat(login(email, PASSWORD, "198.51.100.61").statusCode()).isEqualTo(429);
  }

  @Test
  void ipv6NeighboursInTheSameSlash64ShareTheirKnownStatus() throws Exception {
    String email = "ipv6-" + UUID.randomUUID() + "@example.invalid";
    accounts.register(email, PASSWORD);
    assertThat(login(email, PASSWORD, "2001:db8:60::1").statusCode()).isEqualTo(200);
    assertThat(login(email, "wrong synthetic password", "198.51.100.71").statusCode()).isEqualTo(401);
    assertThat(login(email, "wrong synthetic password", "198.51.100.72").statusCode()).isEqualTo(401);
    assertThat(login(email, PASSWORD, "2001:db8:60::abcd").statusCode()).isEqualTo(200);
    assertThat(login(email, PASSWORD, "2001:db8:61::1").statusCode()).isEqualTo(429);
  }

  private HttpResponse<String> login(String email, String password, String forwarded) throws Exception {
    String body = JSON.createObjectNode().put("email", email).put("password", password).toString();
    return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + ApiPaths.AUTH_LOGIN))
      .timeout(Duration.ofSeconds(10)).header("Content-Type", "application/json").header("X-Forwarded-For", forwarded)
      .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
  }
}
