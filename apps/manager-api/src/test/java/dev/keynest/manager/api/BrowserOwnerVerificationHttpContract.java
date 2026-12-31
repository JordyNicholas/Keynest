package dev.keynest.manager.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.keynest.manager.auth.AuthService;
import dev.keynest.manager.auth.verification.VerificationDelivery;
import dev.keynest.manager.auth.verification.VerificationMail;
import dev.keynest.manager.auth.verification.VerificationStore;
import dev.keynest.manager.http.ApiPaths;
import dev.keynest.manager.security.PasswordHashingService;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * #413 slice 8b: owner email verification with the opt-in browser session, over real filters; run on H2 and
 * PostgreSQL. The proof is bound to the exact initiating cookie session; no mailbox is contacted (mail is mocked
 * ready and the token is taken from the claimed delivery).
 */
@SpringBootTest(properties = {"keynest.rate-limit.enabled=false", "keynest.browser-session.enabled=true",
  "keynest.browser-session.origin=https://keynest.example"})
@AutoConfigureMockMvc
abstract class BrowserOwnerVerificationHttpContract {
  private static final String ORIGIN = "https://keynest.example";
  private static final String PASSWORD = "Synthetic browser passphrase!42";
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final Pattern COOKIE = Pattern.compile("^(__Host-keynest-(?:session|bootstrap))=([A-Za-z0-9_-]*)");

  @Autowired
  MockMvc http;
  @Autowired
  JdbcTemplate jdbc;
  @Autowired
  AuthService auth;
  @Autowired
  PasswordHashingService passwords;
  @Autowired
  VerificationStore store;
  @MockitoBean
  VerificationMail mail;

  private String client;

  private record Signed(String cookie, String csrf) {
  }

  @BeforeEach
  void ready() {
    when(mail.readiness()).thenReturn(VerificationMail.Readiness.READY);
    client = "10.88." + java.util.concurrent.ThreadLocalRandom.current().nextInt(256) + "."
      + java.util.concurrent.ThreadLocalRandom.current().nextInt(1, 255);
    // Leave no claimable delivery from another test behind.
    while (true)
      try (var leftover = store.claimNext().orElse(null)) {
        if (leftover == null)
          break;
      }
  }

  private MockHttpServletResponse send(MockHttpServletRequestBuilder request) throws Exception {
    return http.perform(request.with(served -> {
      served.setScheme("https");
      served.setSecure(true);
      served.setServerName("keynest.example");
      served.setServerPort(443);
      served.setRemoteAddr(client);
      return served;
    })).andReturn().getResponse();
  }

  private static JsonNode body(MockHttpServletResponse response) throws Exception {
    return JSON.readTree(response.getContentAsString());
  }

  private static String cookie(MockHttpServletResponse response, String name) {
    for (String header : response.getHeaders("Set-Cookie")) {
      Matcher match = COOKIE.matcher(header);
      if (match.find() && match.group(1).equals(name) && !match.group(2).isEmpty())
        return match.group(2);
    }
    return null;
  }

  private static MockHttpServletRequestBuilder control(MockHttpServletRequestBuilder request) {
    return request.header("Origin", ORIGIN).header("X-Keynest-Browser", "1").contentType("application/json");
  }

  private Signed signIn(String email) throws Exception {
    var boot = send(control(post(ApiPaths.BROWSER_BOOTSTRAP)).content("{}"));
    String bootCookie = BrowserCredentialParser.BOOTSTRAP_COOKIE + "="
      + cookie(boot, BrowserCredentialParser.BOOTSTRAP_COOKIE);
    var login = send(control(post(ApiPaths.BROWSER_LOGIN)).header("Cookie", bootCookie)
      .header(BrowserCsrfComponents.HEADER, body(boot).path("csrf").asText())
      .content(JSON.createObjectNode().put("email", email).put("password", PASSWORD).toString()));
    assertThat(login.getStatus()).isEqualTo(200);
    return new Signed(
      BrowserCredentialParser.SESSION_COOKIE + "=" + cookie(login, BrowserCredentialParser.SESSION_COOKIE),
      body(login).path("csrf").asText());
  }

  /** An existing owner whose mailbox is not yet verified. */
  private String unverifiedOwner() {
    UUID id = UUID.randomUUID();
    String email = "browser-owner-" + id + "@example.invalid";
    jdbc.update("INSERT INTO users (id,email,password_hash,created_at,legacy_access_granted) VALUES (?,?,?,?,TRUE)", id,
      email, passwords.hash(PasswordHashingService.Work.startup(), PASSWORD), Instant.now().atOffset(ZoneOffset.UTC));
    return email;
  }

  private MockHttpServletResponse request(Signed session, String csrf, String origin, String password)
    throws Exception {
    var request = post(ApiPaths.OWNER_VERIFICATION_REQUEST).contentType("application/json")
      .content(JSON.createObjectNode().put("currentPassword", password).toString()).header("Cookie", session.cookie());
    if (csrf != null)
      request.header(BrowserCsrfComponents.HEADER, csrf);
    if (origin != null)
      request.header("Origin", origin);
    return send(request);
  }

  private MockHttpServletResponse confirm(Signed session, String csrf, String token) throws Exception {
    var request = post(ApiPaths.OWNER_VERIFICATION_CONFIRM).contentType("application/json").header("Origin", ORIGIN)
      .content(JSON.createObjectNode().put("token", token).toString()).header("Cookie", session.cookie());
    if (csrf != null)
      request.header(BrowserCsrfComponents.HEADER, csrf);
    return send(request);
  }

  private static String token(VerificationDelivery delivery) {
    var copy = new AtomicReference<char[]>();
    delivery.useToken(value -> copy.set(value.clone()));
    try {
      return new String(copy.get());
    } finally {
      Arrays.fill(copy.get(), '\0');
    }
  }

  private boolean verified(Signed session) throws Exception {
    var identity = send(get(ApiPaths.BROWSER + "/session").header("Cookie", session.cookie())
      .header(BrowserCsrfComponents.HEADER, session.csrf()));
    assertThat(identity.getStatus()).isEqualTo(200);
    return body(identity).path("emailVerified").asBoolean();
  }

  @Test
  void ownerVerificationIsBoundToTheInitiatingBrowserSession() throws Exception {
    String email = unverifiedOwner();
    var session = signIn(email);
    var sibling = signIn(email);
    var foreign = signIn(unverifiedOwner());
    String bearer = "Bearer " + auth.login(email, PASSWORD).token();
    assertThat(verified(session)).isFalse();

    // Request: CSRF, Origin and the current password on every use; nothing is issued by a refusal.
    for (String csrf : new String[]{null, sibling.csrf(), foreign.csrf(), "synthetic-not-a-presentation"})
      assertThat(request(session, csrf, ORIGIN, PASSWORD).getStatus()).as("request csrf=" + csrf).isEqualTo(403);
    for (String origin : new String[]{null, "null", "https://attacker.example", "http://keynest.example"})
      assertThat(request(session, session.csrf(), origin, PASSWORD).getStatus()).as("request Origin " + origin)
        .isEqualTo(403);
    var wrong = request(session, session.csrf(), ORIGIN, "wrong synthetic password");
    assertThat(wrong.getStatus()).isEqualTo(403);
    assertThat(body(wrong).path("code").asText()).isEqualTo("PASSWORD_VERIFICATION_FAILED");
    assertThat(send(post(ApiPaths.OWNER_VERIFICATION_REQUEST).contentType("application/json").header("Origin", ORIGIN)
      .header("Authorization", bearer).header("Cookie", session.cookie())
      .header(BrowserCsrfComponents.HEADER, session.csrf()).content("{\"currentPassword\":\"x\"}")).getStatus())
      .as("cookie and bearer").isEqualTo(400);
    assertThat(store.claimNext()).as("no delivery from refusals").isEmpty();

    var accepted = request(session, session.csrf(), ORIGIN, PASSWORD);
    assertThat(accepted.getStatus()).isEqualTo(202);
    assertThat(accepted.getHeader("Cache-Control")).isEqualTo("no-store");
    assertThat(accepted.getHeaders("Set-Cookie")).isEmpty();
    String token;
    try (var delivery = store.claimNext().orElseThrow()) {
      token = token(delivery);
    }

    // Confirm: only the initiating session, with its CSRF; other sessions and the bearer cannot use the proof.
    assertThat(confirm(session, null, token).getStatus()).as("confirm without CSRF").isEqualTo(403);
    for (Signed other : new Signed[]{sibling, foreign}) {
      var refused = confirm(other, other.csrf(), token);
      assertThat(refused.getStatus()).isEqualTo(400);
      assertThat(body(refused).path("code").asText()).isEqualTo("VERIFICATION_LINK_INVALID");
    }
    assertThat(send(post(ApiPaths.OWNER_VERIFICATION_CONFIRM).contentType("application/json")
      .header("Authorization", bearer).content(JSON.createObjectNode().put("token", token).toString())).getStatus())
      .as("bearer of the same owner").isEqualTo(400);
    assertThat(verified(session)).as("refusals do not consume or confirm").isFalse();

    var confirmed = confirm(session, session.csrf(), token);
    assertThat(confirmed.getStatus()).isEqualTo(204);
    assertThat(confirmed.getHeaders("Set-Cookie")).isEmpty();
    assertThat(verified(session)).isTrue();
    assertThat(verified(sibling)).as("the owner, not the session, is verified").isTrue();
    assertThat(verified(foreign)).isFalse();
    assertThat(confirm(session, session.csrf(), token).getStatus()).as("single use").isEqualTo(400);
  }

  @Test
  void aProofFromASignedOutSessionCannotBeConfirmed() throws Exception {
    String email = unverifiedOwner();
    var session = signIn(email);
    var later = signIn(email);
    assertThat(request(session, session.csrf(), ORIGIN, PASSWORD).getStatus()).isEqualTo(202);
    String token;
    try (var delivery = store.claimNext().orElseThrow()) {
      token = token(delivery);
    }
    assertThat(send(control(post(ApiPaths.BROWSER_LOGOUT)).header("Cookie", session.cookie())
      .header(BrowserCsrfComponents.HEADER, session.csrf()).content("{}")).getStatus()).isEqualTo(204);
    assertThat(confirm(session, session.csrf(), token).getStatus()).as("signed-out session").isEqualTo(401);
    var other = confirm(later, later.csrf(), token);
    assertThat(other.getStatus()).as("another live session of the owner").isEqualTo(400);
    assertThat(verified(later)).isFalse();
    // A signed-out session also cannot start a new request.
    assertThat(request(session, session.csrf(), ORIGIN, PASSWORD).getStatus()).isEqualTo(401);
  }

  private MockHttpServletResponse confirmFrom(Signed session, String csrf, String origin, String token)
    throws Exception {
    var request = post(ApiPaths.OWNER_VERIFICATION_CONFIRM).contentType("application/json")
      .content(JSON.createObjectNode().put("token", token).toString()).header("Cookie", session.cookie());
    if (csrf != null)
      request.header(BrowserCsrfComponents.HEADER, csrf);
    if (origin != null)
      request.header("Origin", origin);
    return send(request);
  }

  private String claimedToken() {
    try (var delivery = store.claimNext().orElseThrow()) {
      return token(delivery);
    }
  }

  /** #438 review: confirm needs CSRF and Origin like every cookie use; refusals keep the proof. */
  @Test
  void confirmRefusesForeignCsrfAndOriginWithoutConsumingTheProof() throws Exception {
    String email = unverifiedOwner();
    var session = signIn(email);
    var sibling = signIn(email);
    var foreign = signIn(unverifiedOwner());
    assertThat(request(session, session.csrf(), ORIGIN, PASSWORD).getStatus()).isEqualTo(202);
    String token = claimedToken();
    for (String csrf : new String[]{sibling.csrf(), foreign.csrf(), "synthetic-not-a-presentation"})
      assertThat(confirmFrom(session, csrf, ORIGIN, token).getStatus()).as("confirm csrf=" + csrf).isEqualTo(403);
    for (String origin : new String[]{null, "null", "https://attacker.example", "http://keynest.example"})
      assertThat(confirmFrom(session, session.csrf(), origin, token).getStatus()).as("confirm Origin " + origin)
        .isEqualTo(403);
    assertThat(verified(session)).isFalse();
    assertThat(confirmFrom(session, session.csrf(), ORIGIN, token).getStatus()).isEqualTo(204);
  }

  /** #438 review: a bearer-requested proof cannot be confirmed by the same owner's cookie session, and vice versa. */
  @Test
  void proofsDoNotCrossTransportsInEitherDirection() throws Exception {
    String email = unverifiedOwner();
    var session = signIn(email);
    String bearer = "Bearer " + auth.login(email, PASSWORD).token();
    var byBearer = send(post(ApiPaths.OWNER_VERIFICATION_REQUEST).contentType("application/json")
      .header("Authorization", bearer).content(JSON.createObjectNode().put("currentPassword", PASSWORD).toString()));
    assertThat(byBearer.getStatus()).as("bearer request with the flag on").isEqualTo(202);
    String token = claimedToken();
    var crossed = confirm(session, session.csrf(), token);
    assertThat(crossed.getStatus()).isEqualTo(400);
    assertThat(body(crossed).path("code").asText()).isEqualTo("VERIFICATION_LINK_INVALID");
    assertThat(send(post(ApiPaths.OWNER_VERIFICATION_CONFIRM).contentType("application/json")
      .header("Authorization", bearer).content(JSON.createObjectNode().put("token", token).toString())).getStatus())
      .as("the initiating bearer still confirms").isEqualTo(204);
    assertThat(verified(session)).isTrue();
    // Without any credential the routes stay 401 with the flag on.
    for (String path : new String[]{ApiPaths.OWNER_VERIFICATION_REQUEST, ApiPaths.OWNER_VERIFICATION_CONFIRM})
      assertThat(send(post(path).contentType("application/json").header("Origin", ORIGIN).content("{}")).getStatus())
        .as(path).isEqualTo(401);
  }

  @Test
  void tooManyWrongPasswordsSayWhenToTryAgain() throws Exception {
    var session = signIn(unverifiedOwner());
    for (int i = 0; i < 5; i++)
      assertThat(request(session, session.csrf(), ORIGIN, "wrong synthetic password").getStatus()).isEqualTo(403);
    var paused = request(session, session.csrf(), ORIGIN, PASSWORD);
    assertThat(paused.getStatus()).isEqualTo(429);
    assertThat(body(paused).path("code").asText()).isEqualTo("VERIFICATION_BUSY");
    assertThat(Integer.parseInt(paused.getHeader("Retry-After"))).isBetween(1, 30);
  }

  /**
   * #438 review: an immediate second request from a sibling session gets the same generic answer and issues nothing,
   * and a rejected resend keeps the earlier proof (generation replacement is covered by the store contracts).
   */
  @Test
  void anImmediateSiblingResendIsGenericAndKeepsTheEarlierProof() throws Exception {
    String email = unverifiedOwner();
    var session = signIn(email);
    var sibling = signIn(email);
    assertThat(request(session, session.csrf(), ORIGIN, PASSWORD).getStatus()).isEqualTo(202);
    String first = claimedToken();
    var resend = request(sibling, sibling.csrf(), ORIGIN, PASSWORD);
    assertThat(resend.getStatus()).isEqualTo(202);
    assertThat(store.claimNext()).as("no second delivery inside the recipient limit").isEmpty();
    assertThat(confirm(sibling, sibling.csrf(), first).getStatus()).as("still bound to the initiating session")
      .isEqualTo(400);
    assertThat(confirm(session, session.csrf(), first).getStatus()).isEqualTo(204);
    assertThat(verified(sibling)).isTrue();
  }
}
