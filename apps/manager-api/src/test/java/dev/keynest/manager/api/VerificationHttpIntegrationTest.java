package dev.keynest.manager.api;

import dev.keynest.manager.http.ApiPaths;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.keynest.manager.auth.AuthService;
import dev.keynest.manager.auth.UserAccountRepository;
import dev.keynest.manager.auth.verification.VerificationMail;
import dev.keynest.manager.auth.verification.VerificationRequest;
import dev.keynest.manager.auth.verification.VerificationStore;
import dev.keynest.manager.security.PasswordHashingService;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(properties = {
  "spring.datasource.url=jdbc:h2:mem:verification-http;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
  "keynest.rate-limit.enabled=false"})
@AutoConfigureMockMvc(print = org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint.NONE)
class VerificationHttpIntegrationTest {
  @Autowired
  MockMvc mvc;
  @Autowired
  VerificationStore store;
  @Autowired
  AuthService auth;
  @Autowired
  JdbcTemplate jdbc;
  @Autowired
  UserAccountRepository users;
  @Autowired
  PasswordHashingService passwords;
  @MockitoBean
  VerificationMail mail;
  private final ObjectMapper json = new ObjectMapper();

  @BeforeEach
  void reset() {
    for (String table : new String[]{"verification_delivery_jobs", "verification_challenges", "verification_admissions",
      "verification_client_events", "verification_recipients", "verification_clients", "auth_sessions", "users"})
      jdbc.update("DELETE FROM " + table);
    when(mail.readiness()).thenReturn(VerificationMail.Readiness.READY);
  }
  @Test
  void genericKnownUnknownAndSuppressedRequestsReturnTheSamePayloadWithoutDeliveryOrExistence() throws Exception {
    var owner = legacy();
    String unknown = address();
    byte[] expected = request(owner.email());
    assertThat(Arrays.equals(expected, request(unknown))).isTrue();
    assertThat(Arrays.equals(expected, request(owner.email()))).isTrue();
    assertThat(Arrays.equals(expected, request(unknown))).isTrue();
    verify(mail, never()).send(any(), any());
    assertThat(
      jdbc.queryForObject("SELECT COUNT(*) FROM verification_challenges WHERE token_digest IS NOT NULL", Integer.class))
      .isZero();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM verification_admissions", Integer.class)).isEqualTo(2);
  }
  @Test
  void activationRequiresOneLiveSignupProofAndReturnsNoSessionOrAccountMetadata() throws Exception {
    String address = address();
    request(address);
    try (var delivery = store.claimNext().orElseThrow()) {
      char[] token = token(delivery);
      String body = json.writeValueAsString(
        java.util.Map.of("token", new String(token), "newPassword", "Chosen password after proof!42"));
      try {
        mvc.perform(post(ApiPaths.REGISTRATION_ACTIVATE).contentType(MediaType.APPLICATION_JSON).content(body))
          .andExpect(status().isNoContent()).andExpect(header().string("Cache-Control", "no-store"))
          .andExpect(header().doesNotExist("Set-Cookie"))
          .andExpect(result -> assertThat(result.getResponse().getContentAsString().isEmpty()).isTrue());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM auth_sessions", Integer.class)).isZero();
        var owner = users.findByEmailIgnoreCase(address).orElseThrow();
        assertThat(owner.isEmailVerified()).isTrue();
        mvc.perform(post(ApiPaths.REGISTRATION_ACTIVATE).contentType(MediaType.APPLICATION_JSON).content(body))
          .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("VERIFICATION_LINK_INVALID"));
        assertThat(auth.login(address, "Chosen password after proof!42").userId()).isEqualTo(owner.getId());
      } finally {
        Arrays.fill(token, '\0');
      }
    }
  }
  @Test
  void ownerRoutesRequireCurrentPasswordAndTheSameInitiatingSession() throws Exception {
    var owner = legacy();
    for (String route : new String[]{ApiPaths.OWNER_VERIFICATION_REQUEST, ApiPaths.OWNER_VERIFICATION_CONFIRM})
      mvc.perform(post(route).contentType(MediaType.APPLICATION_JSON).content("{}"))
        .andExpect(status().isUnauthorized()).andExpect(header().string("Cache-Control", "no-store"));
    mvc
      .perform(post(ApiPaths.OWNER_VERIFICATION_REQUEST).header("Authorization", owner.token())
        .contentType(MediaType.APPLICATION_JSON).content("{\"currentPassword\":\"wrong\"}"))
      .andExpect(status().isForbidden());
    mvc
      .perform(post(ApiPaths.OWNER_VERIFICATION_REQUEST).header("Authorization", owner.token())
        .contentType(MediaType.APPLICATION_JSON).content("{\"currentPassword\":\"old\"}"))
      .andExpect(status().isAccepted());
    try (var delivery = store.claimNext().orElseThrow()) {
      char[] token = token(delivery);
      try {
        String body = json.writeValueAsString(java.util.Map.of("token", new String(token)));
        var different = auth.login(owner.email(), "old");
        mvc
          .perform(post(ApiPaths.OWNER_VERIFICATION_CONFIRM).header("Authorization", different.token())
            .contentType(MediaType.APPLICATION_JSON).content(body))
          .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("VERIFICATION_LINK_INVALID"));
        mvc
          .perform(post(ApiPaths.OWNER_VERIFICATION_CONFIRM).header("Authorization", owner.token())
            .contentType(MediaType.APPLICATION_JSON).content(body))
          .andExpect(status().isNoContent())
          .andExpect(result -> assertThat(result.getResponse().getContentAsString().isEmpty()).isTrue());
        assertThat(auth.requireUser(owner.token()).isEmailVerified()).isTrue();
      } finally {
        Arrays.fill(token, '\0');
      }
    }
  }
  @Test
  void missingMailIsUniformlyUnavailableWhileExistingOwnerSigninAndMeStayAvailable() throws Exception {
    var owner = legacy();
    when(mail.readiness()).thenReturn(VerificationMail.Readiness.UNCONFIGURED);
    for (String email : new String[]{owner.email(), address()})
      mvc
        .perform(post(ApiPaths.REGISTRATION_REQUEST).contentType(MediaType.APPLICATION_JSON)
          .content(json.writeValueAsString(java.util.Map.of("email", email))))
        .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value("VERIFICATION_UNAVAILABLE"));
    mvc
      .perform(post(ApiPaths.OWNER_VERIFICATION_REQUEST).header("Authorization", owner.token())
        .contentType(MediaType.APPLICATION_JSON).content("{\"currentPassword\":\"old\"}"))
      .andExpect(status().isServiceUnavailable());
    mvc.perform(post(ApiPaths.AUTH_ME).header("Authorization", owner.token()).contentType(MediaType.APPLICATION_JSON)
      .content("{}")).andExpect(status().isOk()).andExpect(jsonPath("$.emailVerified").value(false));
    assertThat(auth.login(owner.email(), "old").userId()).isEqualTo(owner.userId());
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM verification_challenges", Integer.class)).isZero();
  }
  @Test
  void strictJsonRejectsUnknownDuplicatesTrailingDocumentsTypesQueriesAndNonJsonBeforeAdmission() throws Exception {
    for (String body : new String[]{"{}", "[]", "{\"email\":null}", "{\"email\":123}", "{\"email\":{}}",
      "{\"email\":\"a@example.invalid\",\"ownerId\":\"unknown\"}",
      "{\"email\":\"a@example.invalid\",\"email\":\"b@example.invalid\"}", "{\"email\":\"a@example.invalid\"} {}",
      "{\"email\":\"a\\r\\n@example.invalid\"}"}) {
      mvc.perform(post(ApiPaths.REGISTRATION_REQUEST).contentType(MediaType.APPLICATION_JSON).content(body))
        .andExpect(status().isBadRequest()).andExpect(header().string("Cache-Control", "no-store"));
    }
    mvc
      .perform(post(ApiPaths.REGISTRATION_REQUEST).queryParam("email", "a@example.invalid")
        .contentType(MediaType.APPLICATION_JSON).content("{\"email\":\"a@example.invalid\"}"))
      .andExpect(status().isBadRequest());
    mvc.perform(post(ApiPaths.REGISTRATION_REQUEST).contentType(MediaType.APPLICATION_FORM_URLENCODED)
      .content("email=a@example.invalid")).andExpect(status().isBadRequest());
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM verification_challenges", Integer.class)).isZero();
  }
  @Test
  void initiatingTransportCannotBeSelectedThroughPublicRequestBodies() throws Exception {
    var owner = legacy();
    for (String body : new String[]{"{\"currentPassword\":\"old\",\"transport\":\"BROWSER_COOKIE\"}",
      "{\"currentPassword\":\"old\",\"sessionTransport\":\"BEARER\"}"}) {
      mvc.perform(post(ApiPaths.OWNER_VERIFICATION_REQUEST).header("Authorization", owner.token())
        .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isBadRequest());
    }
    mvc
      .perform(post(ApiPaths.REGISTRATION_REQUEST).contentType(MediaType.APPLICATION_JSON)
        .content("{\"email\":\"test@example.invalid\",\"transport\":\"BROWSER_COOKIE\"}"))
      .andExpect(status().isBadRequest());
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM verification_challenges", Integer.class)).isZero();
  }

  @Test
  void byteBoundsApplyToDeclaredRequestsAndTokenOnlyConfirmation() throws Exception {
    for (String route : new String[]{ApiPaths.REGISTRATION_REQUEST, ApiPaths.REGISTRATION_ACTIVATE}) {
      int bound = route.equals(ApiPaths.REGISTRATION_REQUEST) ? 4096 : 400 * 1024;
      mvc.perform(post(route).contentType(MediaType.APPLICATION_JSON).content(" ".repeat(bound + 1)))
        .andExpect(status().isPayloadTooLarge()).andExpect(header().string("Cache-Control", "no-store"));
    }
    var owner = legacy();
    mvc.perform(post(ApiPaths.OWNER_VERIFICATION_CONFIRM).header("Authorization", owner.token())
      .contentType(MediaType.APPLICATION_JSON).content(" ".repeat(4097))).andExpect(status().isPayloadTooLarge());
  }
  @Test
  void scannersAndUnsupportedMethodsNeverConsumeOrActivateAndOldRegistrationStaysGone() throws Exception {
    request(address());
    try (var delivery = store.claimNext().orElseThrow()) {
      for (String route : new String[]{ApiPaths.REGISTRATION_ACTIVATE, ApiPaths.OWNER_VERIFICATION_CONFIRM}) {
        for (var builder : new org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder[]{get(route),
          head(route)}) {
          mvc.perform(builder).andExpect(result -> assertThat(result.getResponse().getStatus()).isIn(401, 405))
            .andExpect(header().string("Cache-Control", "no-store"));
        }
      }
      assertThat(store.canConsume(token(delivery), VerificationRequest.Purpose.NEW_ACCOUNT, null)).isTrue();
      assertThat(users.count()).isZero();
      mvc.perform(post(ApiPaths.AUTH_REGISTER).contentType(MediaType.APPLICATION_JSON).content("{}"))
        .andExpect(status().isGone()).andExpect(jsonPath("$.code").value("REGISTRATION_REQUIRES_VERIFICATION"));
    }
  }
  @Test
  void trustedClientBudgetIgnoresUntrustedForwardedHeadersAndHasNoRecipientRetryHeader() throws Exception {
    for (int i = 0; i < 10; i++)
      mvc.perform(post(ApiPaths.REGISTRATION_REQUEST).header("X-Forwarded-For", "192.0.2." + i)
        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(java.util.Map.of("email", address()))))
        .andExpect(status().isAccepted()).andExpect(header().doesNotExist("Retry-After"));
    mvc
      .perform(post(ApiPaths.REGISTRATION_REQUEST).header("X-Forwarded-For", "192.0.2.99")
        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(java.util.Map.of("email", address()))))
      .andExpect(status().isTooManyRequests()).andExpect(jsonPath("$.code").value("VERIFICATION_BUSY"));
  }
  @Test
  void originPolicyAllowsOnlyConfiguredBrowserOriginsWithoutEchoingPayloads() throws Exception {
    mvc
      .perform(options(ApiPaths.REGISTRATION_REQUEST).header("Origin", "http://localhost:4200")
        .header("Access-Control-Request-Method", "POST").header("Access-Control-Request-Headers", "content-type"))
      .andExpect(status().isOk()).andExpect(header().string("Access-Control-Allow-Origin", "http://localhost:4200"));
    mvc
      .perform(options(ApiPaths.REGISTRATION_REQUEST).header("Origin", "https://unlisted.invalid")
        .header("Access-Control-Request-Method", "POST").header("Access-Control-Request-Headers", "content-type"))
      .andExpect(status().isForbidden());
  }
  private byte[] request(String email) throws Exception {
    return mvc
      .perform(post(ApiPaths.REGISTRATION_REQUEST).contentType(MediaType.APPLICATION_JSON)
        .content(json.writeValueAsString(java.util.Map.of("email", email))))
      .andExpect(status().isAccepted()).andExpect(header().string("Cache-Control", "no-store"))
      .andExpect(header().doesNotExist("Set-Cookie")).andExpect(header().doesNotExist("Retry-After")).andReturn()
      .getResponse().getContentAsByteArray();
  }
  private AuthService.AuthResponse legacy() {
    UUID id = UUID.randomUUID();
    String email = "legacy-" + id + "@example.invalid";
    jdbc.update("INSERT INTO users (id,email,password_hash,created_at,legacy_access_granted) VALUES (?,?,?,?,TRUE)", id,
      email, passwords.hash(dev.keynest.manager.security.PasswordHashingService.Work.startup(), "old"),
      Instant.now().atOffset(ZoneOffset.UTC));
    return auth.login(email, "old");
  }
  private String address() {
    return "new-" + UUID.randomUUID() + "@example.invalid";
  }
  private char[] token(dev.keynest.manager.auth.verification.VerificationDelivery delivery) {
    var copy = new AtomicReference<char[]>();
    delivery.useToken(value -> copy.set(value.clone()));
    return copy.get();
  }
}
