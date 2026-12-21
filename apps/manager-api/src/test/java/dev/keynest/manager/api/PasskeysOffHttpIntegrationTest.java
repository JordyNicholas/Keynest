package dev.keynest.manager.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.keynest.manager.auth.secondfactor.TotpCodes;
import dev.keynest.manager.http.ApiPaths;
import dev.keynest.manager.security.PasswordHashingService;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * ADR-0034 §2: with browser sessions off there are no passkeys. The routes answer 404, the status says so, and an
 * account whose Passkey required switch was turned on elsewhere signs in with its authenticator code, so no owner is
 * locked out by the operator's configuration.
 */
@SpringBootTest(properties = {"keynest.rate-limit.enabled=false", "keynest.second-factor.setup-enabled=true",
  "keynest.browser-session.enabled=false",
  "spring.datasource.url=jdbc:h2:mem:passkeys-off;MODE=PostgreSQL;DB_CLOSE_DELAY=-1"})
@AutoConfigureMockMvc
class PasskeysOffHttpIntegrationTest {
  private static final String PASSWORD = "Synthetic passkeys-off passphrase!42";
  private static final ObjectMapper JSON = new ObjectMapper();
  @Autowired
  MockMvc http;
  @Autowired
  JdbcTemplate jdbc;
  @Autowired
  PasswordHashingService passwords;

  @Test
  void passkeyRoutesAnswer404AndTheSwitchIsNotEnforced() throws Exception {
    UUID id = UUID.randomUUID();
    String email = "passkeys-off-" + id + "@example.invalid";
    jdbc.update("INSERT INTO users (id,email,password_hash,created_at,legacy_access_granted) VALUES (?,?,?,?,TRUE)", id,
      email, passwords.hash(PasswordHashingService.Work.startup(), PASSWORD), Instant.now().atOffset(ZoneOffset.UTC));
    String token = body(send(post(ApiPaths.AUTH_LOGIN).contentType("application/json")
      .content(JSON.createObjectNode().put("email", email).put("password", PASSWORD).toString()))).path("token")
      .asText();
    String secret = body(
      send(bearer(post(ApiPaths.ACCOUNT_SECOND_FACTOR_SETUP), token, "{\"password\":\"" + PASSWORD + "\"}")))
      .path("secret").asText();
    Instant confirmed = Instant.now();
    assertThat(send(bearer(post(ApiPaths.ACCOUNT_SECOND_FACTOR_CONFIRM), token,
      "{\"code\":\"" + TotpCodes.at(secret, confirmed) + "\"}")).getStatus()).isEqualTo(200);

    var list = send(get(ApiPaths.ACCOUNT_PASSKEYS).header("Authorization", "Bearer " + token));
    assertThat(list.getStatus()).isEqualTo(404);
    assertThat(body(list).path("code").asText()).isEqualTo("PASSKEY_UNAVAILABLE");
    assertThat(send(bearer(post(ApiPaths.ACCOUNT_PASSKEYS_OPTIONS), token, "{}")).getStatus()).isEqualTo(404);
    JsonNode status = body(send(get(ApiPaths.ACCOUNT_SECOND_FACTOR).header("Authorization", "Bearer " + token)));
    assertThat(status.path("passkeysAvailable").asBoolean()).isFalse();
    assertThat(status.path("passkeyRequired").asBoolean()).isFalse();

    // The switch was turned on while passkeys worked (here written directly): not enforced, so a code signs in.
    jdbc.update("UPDATE account_second_factor SET passkey_required = TRUE WHERE owner_id = ?", id);
    String challenge = body(send(post(ApiPaths.AUTH_LOGIN).contentType("application/json")
      .content(JSON.createObjectNode().put("email", email).put("password", PASSWORD).toString()))).path("challenge")
      .asText();
    var signedIn = send(
      post(ApiPaths.AUTH_LOGIN_SECOND_FACTOR).contentType("application/json").content(JSON.createObjectNode()
        .put("challenge", challenge).put("code", TotpCodes.at(secret, confirmed.plusSeconds(30))).toString()));
    assertThat(signedIn.getStatus()).isEqualTo(200);
  }

  private static MockHttpServletRequestBuilder bearer(MockHttpServletRequestBuilder request, String token,
    String content) {
    return request.contentType("application/json").header("Authorization", "Bearer " + token).content(content);
  }

  private MockHttpServletResponse send(MockHttpServletRequestBuilder request) throws Exception {
    return http.perform(request).andReturn().getResponse();
  }

  private static JsonNode body(MockHttpServletResponse response) throws Exception {
    return JSON.readTree(response.getContentAsString());
  }
}
