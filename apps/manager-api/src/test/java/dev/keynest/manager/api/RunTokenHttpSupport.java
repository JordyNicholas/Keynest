package dev.keynest.manager.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.keynest.manager.auth.secondfactor.TestAuthenticator;
import dev.keynest.manager.auth.secondfactor.TotpCodes;
import dev.keynest.manager.http.ApiPaths;
import dev.keynest.manager.security.PasswordHashingService;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.bean.override.convention.TestBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** Owners, browser sessions, Vault items and run tokens over HTTP, for the run token tests (ADR-0043). */
abstract class RunTokenHttpSupport {
  static final String ORIGIN = "https://keynest.example";
  static final String PASSWORD = "Synthetic run token passphrase!42";
  static final String SECRET = "aB2#cD3$eF4%gH5&jK6*";
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final Pattern COOKIE = Pattern.compile("^(__Host-keynest-(?:session|bootstrap))=([A-Za-z0-9_-]*)");
  static final SecondFactorHttpContract.MutableClock CLOCK = new SecondFactorHttpContract.MutableClock();

  @TestBean(name = "vaultQueryClock", methodName = "testClock")
  Clock clock;
  @Autowired
  MockMvc http;
  @Autowired
  JdbcTemplate jdbc;
  @Autowired
  PasswordHashingService passwords;

  String client;

  static Clock testClock() {
    return CLOCK;
  }

  /** Several classes share this clock in one JVM, and some move it by days. */
  @BeforeAll
  static void clockFromNow() {
    CLOCK.advance(Duration.between(CLOCK.instant(), Instant.now()).toSeconds());
  }

  @BeforeEach
  void newClient() {
    client = "10.81." + java.util.concurrent.ThreadLocalRandom.current().nextInt(256) + "."
      + java.util.concurrent.ThreadLocalRandom.current().nextInt(1, 255);
    CLOCK.advance(120);
    CLOCK.toMidStep();
  }

  record Owner(UUID id, String email, String secret, String token, List<String> recovery) {
  }

  record Signed(String cookie, String csrf) {
  }

  record BrowserStart(String bootCookie, String csrf, String challenge, JsonNode json) {
  }

  /** A token as its owner saw it once. */
  record Made(String token, UUID id) {
  }

  // ---- run tokens ----------------------------------------------------------------------------------------------------

  /** The body for a token with {@code variables} as name and item ID pairs, proven with the password alone. */
  static ObjectNode wanted(Object... variables) {
    ObjectNode body = json().put("name", "Website deploy").put("expiresInDays", 30).put("password", PASSWORD);
    var list = body.putArray("variables");
    for (int i = 0; i < variables.length; i += 2)
      list.addObject().put("name", (String) variables[i]).put("itemId", variables[i + 1].toString());
    return body;
  }

  MockHttpServletResponse make(Signed browser, ObjectNode request) throws Exception {
    return send(browserPost(ApiPaths.ACCOUNT_RUN_TOKENS, browser, request));
  }

  Made made(Signed browser, ObjectNode request) throws Exception {
    var answer = make(browser, request);
    assertThat(answer.getStatus()).as(answer.getContentAsString()).isEqualTo(200);
    JsonNode body = body(answer);
    return new Made(body.path("token").asText(), UUID.fromString(body.path("details").path("id").asText()));
  }

  MockHttpServletResponse run(String token) throws Exception {
    return send(post(ApiPaths.RUN_SECRETS).header("Authorization", "Bearer " + token));
  }

  JsonNode tokens(Signed browser) throws Exception {
    var answer = send(browserGet(ApiPaths.ACCOUNT_RUN_TOKENS, browser));
    assertThat(answer.getStatus()).isEqualTo(200);
    return body(answer);
  }

  static String revoke(UUID id) {
    return ApiPaths.ACCOUNT_RUN_TOKENS + "/" + id + "/revoke";
  }

  UUID item(Signed browser, String label, String password, String kind) throws Exception {
    ObjectNode body = json().put("label", label).put("password", password);
    if (kind != null)
      body.put("kind", kind);
    var answer = send(browserPost(ApiPaths.VAULT_ITEMS, browser, body));
    assertThat(answer.getStatus()).as(answer.getContentAsString()).isEqualTo(200);
    return UUID.fromString(body(answer).path("id").asText());
  }

  int rows(Owner owner) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM run_tokens WHERE owner_id = ?", Integer.class, owner.id());
  }

  // ---- accounts and sessions -------------------------------------------------------------------------------------------

  JsonNode check(Signed browser, String purpose) throws Exception {
    var answer = send(control(post(ApiPaths.BROWSER_PASSKEY_CHECK)).header("Cookie", browser.cookie())
      .header(BrowserCsrfComponents.HEADER, browser.csrf()).content(json().put("purpose", purpose).toString()));
    assertThat(answer.getStatus()).isEqualTo(200);
    return body(answer).path("passkey");
  }

  TestAuthenticator addPasskey(Owner owner, Signed browser) throws Exception {
    var authenticator = new TestAuthenticator(ORIGIN, "keynest.example");
    var options = send(browserPost(ApiPaths.ACCOUNT_PASSKEYS_OPTIONS, browser,
      json().put("password", PASSWORD).put("code", nextCode(owner))));
    var added = send(browserPost(ApiPaths.ACCOUNT_PASSKEYS, browser,
      json().put("name", "Key").put("credential", authenticator.register(body(options).path("options")))));
    assertThat(added.getStatus()).isEqualTo(200);
    return authenticator;
  }

  MockHttpServletResponse changePassword(Signed browser, String current, String next) throws Exception {
    return send(control(post(ApiPaths.BROWSER_PASSWORD)).header("Cookie", browser.cookie())
      .header(BrowserCsrfComponents.HEADER, browser.csrf())
      .content(json().put("currentPassword", current).put("newPassword", next).toString()));
  }

  /** The next 30-second step's code: each step's code is accepted once. */
  static String nextCode(Owner owner) {
    CLOCK.advance(30);
    return TotpCodes.at(owner.secret(), CLOCK.instant());
  }

  /** Six digits that no step near now accepts. */
  static String wrongCode(Owner owner) {
    List<String> near = new ArrayList<>();
    for (int step = -3; step <= 3; step++)
      near.add(TotpCodes.at(owner.secret(), CLOCK.instant().plusSeconds(30L * step)));
    for (int i = 0;; i++) {
      String candidate = String.format("%06d", i);
      if (!near.contains(candidate))
        return candidate;
    }
  }

  @SafeVarargs
  static <T> List<T> together(Callable<T>... work) throws Exception {
    var start = new CountDownLatch(1);
    try (var pool = Executors.newFixedThreadPool(work.length)) {
      var pending = new ArrayList<java.util.concurrent.Future<T>>();
      for (Callable<T> one : work)
        pending.add(pool.submit(() -> {
          start.await();
          return one.call();
        }));
      start.countDown();
      List<T> results = new ArrayList<>();
      for (var one : pending)
        results.add(one.get());
      return results;
    }
  }

  Owner owner() {
    UUID id = UUID.randomUUID();
    String email = "run-token-" + id + "@example.invalid";
    jdbc.update("INSERT INTO users (id,email,password_hash,created_at,legacy_access_granted) VALUES (?,?,?,?,TRUE)", id,
      email, passwords.hash(PasswordHashingService.Work.startup(), PASSWORD), Instant.now().atOffset(ZoneOffset.UTC));
    return new Owner(id, email, null, null, List.of());
  }

  /** An owner with two-step sign-in on and a bearer session that stayed. */
  Owner enabledOwner() throws Exception {
    return enable(owner());
  }

  Owner enable(Owner owner) throws Exception {
    var login = send(post(ApiPaths.AUTH_LOGIN).contentType("application/json")
      .content(json().put("email", owner.email()).put("password", PASSWORD).toString()));
    String token = body(login).path("token").asText();
    var setup = send(post(ApiPaths.ACCOUNT_SECOND_FACTOR_SETUP).contentType("application/json")
      .header("Authorization", "Bearer " + token).content(json().put("password", PASSWORD).toString()));
    String secret = body(setup).path("secret").asText();
    var confirm = send(post(ApiPaths.ACCOUNT_SECOND_FACTOR_CONFIRM).contentType("application/json")
      .header("Authorization", "Bearer " + token)
      .content(json().put("code", TotpCodes.at(secret, CLOCK.instant())).toString()));
    assertThat(confirm.getStatus()).isEqualTo(200);
    List<String> recovery = new ArrayList<>();
    body(confirm).path("recoveryCodes").forEach(node -> recovery.add(node.asText()));
    return new Owner(owner.id(), owner.email(), secret, token, recovery);
  }

  Signed browserSignIn(Owner owner) throws Exception {
    var signedIn = send(browserFinish(browserPassword(owner.email()), "code", nextCode(owner)));
    assertThat(signedIn.getStatus()).isEqualTo(200);
    return signed(signedIn);
  }

  Signed browserSignInPasswordOnly(String email) throws Exception {
    var boot = send(control(post(ApiPaths.BROWSER_BOOTSTRAP)).content("{}"));
    var login = send(control(post(ApiPaths.BROWSER_LOGIN))
      .header("Cookie",
        BrowserCredentialParser.BOOTSTRAP_COOKIE + "=" + cookie(boot, BrowserCredentialParser.BOOTSTRAP_COOKIE))
      .header(BrowserCsrfComponents.HEADER, body(boot).path("csrf").asText())
      .content(json().put("email", email).put("password", PASSWORD).toString()));
    assertThat(login.getStatus()).isEqualTo(200);
    return signed(login);
  }

  static Signed signed(MockHttpServletResponse signedIn) throws Exception {
    return new Signed(
      BrowserCredentialParser.SESSION_COOKIE + "=" + cookie(signedIn, BrowserCredentialParser.SESSION_COOKIE),
      body(signedIn).path("csrf").asText());
  }

  BrowserStart browserPassword(String email) throws Exception {
    var boot = send(control(post(ApiPaths.BROWSER_BOOTSTRAP)).content("{}"));
    String bootCookie = BrowserCredentialParser.BOOTSTRAP_COOKIE + "="
      + cookie(boot, BrowserCredentialParser.BOOTSTRAP_COOKIE);
    String csrf = body(boot).path("csrf").asText();
    var answer = send(
      control(post(ApiPaths.BROWSER_LOGIN)).header("Cookie", bootCookie).header(BrowserCsrfComponents.HEADER, csrf)
        .content(json().put("email", email).put("password", PASSWORD).toString()));
    JsonNode json = body(answer);
    assertThat(json.path("secondFactorRequired").asBoolean()).isTrue();
    return new BrowserStart(bootCookie, csrf, json.path("challenge").asText(), json);
  }

  static MockHttpServletRequestBuilder browserFinish(BrowserStart start, String field, String value) {
    return control(post(ApiPaths.BROWSER_LOGIN_SECOND_FACTOR)).header("Cookie", start.bootCookie())
      .header(BrowserCsrfComponents.HEADER, start.csrf())
      .content(json().put("challenge", start.challenge()).put(field, value).toString());
  }

  static MockHttpServletRequestBuilder browserPost(String path, Signed session, ObjectNode content) {
    return post(path).contentType("application/json").header("Origin", ORIGIN).header("Cookie", session.cookie())
      .header(BrowserCsrfComponents.HEADER, session.csrf()).content(content.toString());
  }

  static MockHttpServletRequestBuilder browserGet(String path, Signed session) {
    return get(path).header("Cookie", session.cookie()).header(BrowserCsrfComponents.HEADER, session.csrf());
  }

  static MockHttpServletRequestBuilder control(MockHttpServletRequestBuilder request) {
    return request.header("Origin", ORIGIN).header("X-Keynest-Browser", "1").contentType("application/json");
  }

  static ObjectNode json() {
    return JSON.createObjectNode();
  }

  long events(Owner owner, String action, String outcome) throws InterruptedException {
    long found = 0;
    for (int i = 0; i < 50 && found == 0; i++) {
      found = jdbc.queryForObject(
        "SELECT COUNT(*) FROM security_events WHERE account_id = ? AND action = ? AND outcome = ?", Long.class,
        owner.id(), action, outcome);
      if (found == 0)
        Thread.sleep(100);
    }
    return found;
  }

  MockHttpServletResponse send(MockHttpServletRequestBuilder request) throws Exception {
    return http.perform(request.with(served -> {
      served.setScheme("https");
      served.setSecure(true);
      served.setServerName("keynest.example");
      served.setServerPort(443);
      served.setRemoteAddr(client);
      return served;
    })).andReturn().getResponse();
  }

  static JsonNode body(MockHttpServletResponse response) throws Exception {
    return JSON.readTree(response.getContentAsString());
  }

  static String error(MockHttpServletResponse response) throws Exception {
    return body(response).path("error").asText();
  }

  static String cookie(MockHttpServletResponse response, String name) {
    for (String header : response.getHeaders("Set-Cookie")) {
      Matcher match = COOKIE.matcher(header);
      if (match.find() && match.group(1).equals(name) && !match.group(2).isEmpty())
        return match.group(2);
    }
    return null;
  }
}
