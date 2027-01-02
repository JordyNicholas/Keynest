package dev.keynest.manager.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.keynest.manager.http.ApiPaths;
import dev.keynest.manager.testing.TestAccounts;
import java.util.List;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** #413 slice 1+2: the opt-in browser cookie lifecycle over real filters; run on H2 and PostgreSQL. */
@SpringBootTest(properties = {"keynest.rate-limit.enabled=false", "keynest.browser-session.enabled=true",
  "keynest.browser-session.origin=https://keynest.example"})
@AutoConfigureMockMvc
@org.junit.jupiter.api.extension.ExtendWith(org.springframework.boot.test.system.OutputCaptureExtension.class)
abstract class BrowserLifecycleHttpContract {
  private static final String ORIGIN = "https://keynest.example";
  private static final String PASSWORD = "Synthetic browser passphrase!42";
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final Pattern COOKIE = Pattern
    .compile("^(__Host-keynest-(?:session|bootstrap))=([A-Za-z0-9_-]*)(.*)$");

  /** A distinct client per test, so the per-client bootstrap quota never couples tests by execution order. */
  private final String client = "10.77." + java.util.concurrent.ThreadLocalRandom.current().nextInt(256) + "."
    + java.util.concurrent.ThreadLocalRandom.current().nextInt(1, 255);

  @Autowired
  MockMvc http;
  @Autowired
  TestAccounts accounts;
  @Autowired
  javax.sql.DataSource data;
  @Autowired
  org.springframework.context.ApplicationContext context;
  /** Delegates to the real bean; #441 failure tests arm a commit-time failure on one owner transaction only. */
  @org.springframework.test.context.bean.override.mockito.MockitoSpyBean
  dev.keynest.manager.auth.OwnerSessionProof ownerProof;

  private int bootstraps() {
    return new org.springframework.jdbc.core.JdbcTemplate(data)
      .queryForObject("SELECT COUNT(*) FROM browser_csrf_bootstraps", Integer.class);
  }

  private static MockHttpServletRequestBuilder control(MockHttpServletRequestBuilder request) {
    return request.header("Origin", ORIGIN).header("X-Keynest-Browser", "1").contentType("application/json");
  }

  /** Every request is served as https://keynest.example, so a matching Origin is same-origin as in production. */
  private MockHttpServletResponse send(MockHttpServletRequestBuilder request) throws Exception {
    return send(request, "keynest.example", client);
  }

  private MockHttpServletResponse send(MockHttpServletRequestBuilder request, String host, String client)
    throws Exception {
    return http.perform(request.with(served -> {
      served.setScheme("https");
      served.setSecure(true);
      served.setServerName(host);
      served.setServerPort(443);
      served.setRemoteAddr(client);
      return served;
    })).andReturn().getResponse();
  }

  private record Signed(String cookie, String csrf) {
  }

  /** Bootstrap and sign in from a fresh client; returns the session Cookie header value and its CSRF value. */
  private Signed signIn(String email, String password) throws Exception {
    var boot = send(control(post(ApiPaths.BROWSER_BOOTSTRAP)).content("{}"));
    String bootCookie = BrowserCredentialParser.BOOTSTRAP_COOKIE + "="
      + cookie(boot, BrowserCredentialParser.BOOTSTRAP_COOKIE, "300");
    var login = send(control(post(ApiPaths.BROWSER_LOGIN)).header("Cookie", bootCookie)
      .header(BrowserCsrfComponents.HEADER, body(boot).path("csrf").asText())
      .content(JSON.createObjectNode().put("email", email).put("password", password).toString()));
    assertThat(login.getStatus()).isEqualTo(200);
    return new Signed(
      BrowserCredentialParser.SESSION_COOKIE + "=" + cookie(login, BrowserCredentialParser.SESSION_COOKIE, null),
      body(login).path("csrf").asText());
  }

  private int discover(Signed session) throws Exception {
    return send(get(ApiPaths.BROWSER + "/session").header("Cookie", session.cookie())
      .header(BrowserCsrfComponents.HEADER, session.csrf())).getStatus();
  }

  @Test
  void logoutRevokesOnlyTheActingSession() throws Exception {
    var owner = accounts.register(UUID.randomUUID() + "@example.invalid", PASSWORD);
    var first = signIn(owner.email(), PASSWORD);
    var second = signIn(owner.email(), PASSWORD);
    var refused = send(control(post(ApiPaths.BROWSER_LOGOUT)).header("Cookie", first.cookie())
      .header(BrowserCsrfComponents.HEADER, first.csrf()).content("{\"x\":1}"));
    assertThat(refused.getStatus()).as("non-empty logout body").isEqualTo(400);
    assertThat(refused.getHeader("Cache-Control")).isEqualTo("no-store");
    assertThat(discover(first)).as("still live after a refused logout").isEqualTo(200);
    assertThat(send(control(post(ApiPaths.BROWSER_LOGOUT)).header("Cookie", first.cookie())
      .header(BrowserCsrfComponents.HEADER, second.csrf()).content("{}")).getStatus()).as("another session's CSRF")
      .isEqualTo(403);
    assertThat(send(control(post(ApiPaths.BROWSER_LOGOUT)).header("Cookie", first.cookie())
      .header(BrowserCsrfComponents.HEADER, first.csrf()).content("{}")).getStatus()).isEqualTo(204);
    assertThat(discover(first)).isEqualTo(401);
    assertThat(discover(second)).as("other browser session survives").isEqualTo(200);
    assertThat(send(post(ApiPaths.AUTH + "/me").header("Authorization", "Bearer " + owner.token())).getStatus())
      .as("bearer session survives").isEqualTo(200);
  }

  /** ADR-0027 §7: a finished sign-in names its owner, and cookie requests do once the session and CSRF check pass. */
  @Test
  void browserSessionEventsNameTheOwnerOnlyOnceSignedIn() throws Exception {
    var owner = accounts.register(UUID.randomUUID() + "@example.invalid", PASSWORD);
    var session = signIn(owner.email(), PASSWORD);
    assertThat(send(
      get(ApiPaths.VAULT_ITEMS).header("Cookie", session.cookie()).header(BrowserCsrfComponents.HEADER, session.csrf()))
      .getStatus()).isEqualTo(200);
    assertThat(send(control(post(ApiPaths.BROWSER_LOGOUT)).header("Cookie", session.cookie())
      .header(BrowserCsrfComponents.HEADER, session.csrf()).content("{}")).getStatus()).isEqualTo(204);
    context.getBean(dev.keynest.manager.security.SecurityEventStore.class).flush();
    var jdbc = new org.springframework.jdbc.core.JdbcTemplate(data);
    assertThat(jdbc.queryForList("SELECT action FROM security_events WHERE account_id = ? ORDER BY occurred_at",
      String.class, owner.userId())).containsExactly("BROWSER_LOGIN", "VAULT_LIST", "BROWSER_LOGOUT");
  }

  @Test
  void staleSessionAtLoginIsRefusedAndExpired() throws Exception {
    var owner = accounts.register(UUID.randomUUID() + "@example.invalid", PASSWORD);
    var session = signIn(owner.email(), PASSWORD);
    assertThat(send(control(post(ApiPaths.BROWSER_LOGOUT)).header("Cookie", session.cookie())
      .header(BrowserCsrfComponents.HEADER, session.csrf()).content("{}")).getStatus()).isEqualTo(204);
    var stale = send(control(post(ApiPaths.BROWSER_LOGIN)).header("Cookie", session.cookie())
      .header(BrowserCsrfComponents.HEADER, session.csrf())
      .content(JSON.createObjectNode().put("email", owner.email()).put("password", PASSWORD).toString()));
    assertThat(stale.getStatus()).isEqualTo(401);
    assertThat(expires(stale, BrowserCredentialParser.SESSION_COOKIE)).isTrue();
    assertThat(expires(stale, BrowserCredentialParser.BOOTSTRAP_COOKIE)).isTrue();
    assertThat(stale.getHeader("Cache-Control")).isEqualTo("no-store");
  }

  @Test
  void bootstrapQuotaAndLoginThrottleReturn429WithRetryAfter() throws Exception {
    String client = "198.51.100." + (1 + Math.floorMod(UUID.randomUUID().hashCode(), 200));
    MockHttpServletResponse last = null;
    for (int attempt = 0; attempt < 11; attempt++)
      last = send(control(post(ApiPaths.BROWSER_BOOTSTRAP)).content("{}"), "keynest.example", client);
    assertThat(last.getStatus()).as("11th bootstrap from one client").isEqualTo(429);
    assertThat(last.getHeader("Retry-After")).isEqualTo("60");
    assertThat(last.getHeaders("Set-Cookie")).isEmpty();
    assertThat(last.getHeader("Cache-Control")).isEqualTo("no-store");
    assertThat(last.getContentAsString()).isEqualTo("{\"error\":\"browser_rate_limited\"}");

    var owner = accounts.register(UUID.randomUUID() + "@example.invalid", PASSWORD);
    var boot = send(control(post(ApiPaths.BROWSER_BOOTSTRAP)).content("{}"));
    String bootCookie = BrowserCredentialParser.BOOTSTRAP_COOKIE + "="
      + cookie(boot, BrowserCredentialParser.BOOTSTRAP_COOKIE, "300");
    String csrf = body(boot).path("csrf").asText();
    MockHttpServletResponse throttled = null;
    for (int attempt = 0; attempt < 8 && (throttled == null || throttled.getStatus() != 429); attempt++)
      throttled = send(control(post(ApiPaths.BROWSER_LOGIN)).header("Cookie", bootCookie)
        .header(BrowserCsrfComponents.HEADER, csrf).content(JSON.createObjectNode().put("email", owner.email())
          .put("password", "wrong synthetic password value").toString()));
    assertThat(throttled.getStatus()).isEqualTo(429);
    assertThat(throttled.getHeader("Retry-After")).matches("[1-9][0-9]*");
    assertThat(throttled.getContentAsString()).isEqualTo("{\"error\":\"browser_rate_limited\"}");
  }

  @Test
  void ambiguousCredentialsAreRefusedOutsideTheBrowserRoutes() throws Exception {
    var owner = accounts.register(UUID.randomUUID() + "@example.invalid", PASSWORD);
    var session = signIn(owner.email(), PASSWORD);
    var mixed = send(post(ApiPaths.AUTH + "/me").header("Authorization", "Bearer " + owner.token()).header("Cookie",
      session.cookie()));
    assertThat(mixed.getStatus()).as("bearer plus browser cookie").isEqualTo(400);
    assertThat(mixed.getHeader("Cache-Control")).isEqualTo("no-store");
    assertThat(send(post(ApiPaths.AUTH_LOGIN).contentType("application/json").header("Cookie", session.cookie())
      .content(JSON.createObjectNode().put("email", owner.email()).put("password", PASSWORD).toString())).getStatus())
      .as("browser cookie on bearer issuance").isEqualTo(400);
    assertThat(send(
      get(ApiPaths.VAULT_ITEMS).header("Authorization", "Bearer " + owner.token()).header("Cookie", session.cookie()))
      .getStatus()).as("mixed on a Vault route").isEqualTo(400);
    // #413 slice 3: Vault reads accept a cookie only with its CSRF; without it the read is refused.
    assertThat(send(get(ApiPaths.VAULT_ITEMS).header("Cookie", session.cookie())).getStatus())
      .as("a cookie without CSRF on a Vault read").isEqualTo(403);
    // #413 slice 6: Vault item writes likewise need the CSRF; a bearer-only route answers a lone cookie with 401.
    assertThat(send(post(ApiPaths.VAULT_ITEMS).header("Origin", ORIGIN).header("Cookie", session.cookie())
      .contentType("application/json").content("{}")).getStatus()).as("a cookie without CSRF on a Vault write")
      .isEqualTo(403);
    assertThat(send(put(ApiPaths.ACCOUNT_PASSWORD_POLICY).header("Origin", ORIGIN).header("Cookie", session.cookie())
      .contentType("application/json").content("{}")).getStatus()).as("a cookie without CSRF on the account policy")
      .isEqualTo(403);
    assertThat(send(get(ApiPaths.VAULT_ITEMS).header("Authorization", "Bearer " + owner.token()).header("Cookie",
      BrowserCredentialParser.SESSION_COOKIE + "=short")).getStatus()).as("malformed recognized cookie").isEqualTo(400);
    assertThat(
      send(get(ApiPaths.VAULT_ITEMS).header("Authorization", "Bearer " + owner.token()).header("Cookie", "unrelated=1"))
        .getStatus())
      .as("unrelated cookies are ignored").isEqualTo(200);
    // Refused before identity: no bearer, or an invalid one, still gets the fixed 400 rather than 401.
    assertThat(
      send(get(ApiPaths.VAULT_ITEMS).header("Cookie", BrowserCredentialParser.SESSION_COOKIE + "=short")).getStatus())
      .as("malformed cookie without bearer").isEqualTo(400);
    assertThat(
      send(get(ApiPaths.VAULT_ITEMS).header("Authorization", "Bearer not-a-session").header("Cookie", session.cookie()))
        .getStatus())
      .as("mixed with an invalid bearer").isEqualTo(400);
    // Encoded and path-parameter variants route to the same handlers, so they must be refused the same way.
    for (String variant : List.of("/api/v1/%61uth/login", "/api/v1/auth;x=1/login", "/api/v1/auth/login;x=1"))
      assertThat(
        send(post(java.net.URI.create(variant)).contentType("application/json").header("Cookie", session.cookie())
          .content(JSON.createObjectNode().put("email", owner.email()).put("password", PASSWORD).toString()))
          .getStatus())
        .as(variant).isEqualTo(400);
    assertThat(send(get(ApiPaths.VAULT_ITEMS).header("Authorization", "Bearer " + owner.token())).getStatus())
      .as("bearer alone unchanged").isEqualTo(200);
  }

  private static JsonNode body(MockHttpServletResponse response) throws Exception {
    return JSON.readTree(response.getContentAsString());
  }

  /**
   * Returns the cookie value for {@code name} from Set-Cookie and checks its attributes. MockMvc re-serializes cookies
   * (adding Expires), so exact raw header strings are pinned by the BrowserCookieWriter component tests instead.
   */
  private static String cookie(MockHttpServletResponse response, String name, String maxAge) {
    String value = null;
    for (String header : response.getHeaders("Set-Cookie")) {
      Matcher match = COOKIE.matcher(header);
      assertThat(match.matches()).as(header).isTrue();
      if (match.group(1).equals(name) && !match.group(2).isEmpty()) {
        attributes(match.group(3), maxAge);
        value = match.group(2);
      }
    }
    return value;
  }

  private static void attributes(String attributes, String maxAge) {
    var parts = List.of(attributes.substring(2).split("; "));
    assertThat(parts).contains("Path=/", "Secure", "HttpOnly", "SameSite=Lax");
    assertThat(parts).noneMatch(part -> part.startsWith("Domain"));
    if (maxAge == null)
      assertThat(parts).noneMatch(part -> part.startsWith("Max-Age") || part.startsWith("Expires"));
    else
      assertThat(parts).contains("Max-Age=" + maxAge);
  }

  private static boolean expires(MockHttpServletResponse response, String name) {
    for (String header : response.getHeaders("Set-Cookie")) {
      Matcher match = COOKIE.matcher(header);
      if (match.matches() && match.group(1).equals(name) && match.group(2).isEmpty()) {
        attributes(match.group(3), "0");
        return true;
      }
    }
    return false;
  }

  private static void secretFree(MockHttpServletResponse response, String... secrets) throws Exception {
    assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
    for (String secret : secrets)
      if (secret != null)
        assertThat(response.getContentAsString()).doesNotContain(secret);
  }

  /** A browser read: same-origin, so POSTs carry the matching Origin a browser would send. */
  private MockHttpServletResponse read(java.util.function.Supplier<MockHttpServletRequestBuilder> route,
    Signed cookieOf, String csrf) throws Exception {
    var request = route.get().header("Origin", ORIGIN).header("Cookie", cookieOf.cookie());
    if (csrf != null)
      request.header(BrowserCsrfComponents.HEADER, csrf);
    return send(request);
  }

  @Test
  void vaultReadsAndRevealAcceptTheCookieWithCsrfOnEveryUseAndNothingElse() throws Exception {
    var owner = accounts.register(UUID.randomUUID() + "@example.invalid", PASSWORD);
    String bearer = "Bearer " + owner.token();
    var created = send(post(ApiPaths.VAULT_ITEMS).header("Authorization", bearer).contentType("application/json")
      .content("{\"label\":\"Cookie read target\",\"username\":\"owner@example.invalid\",\"generate\":true}"));
    assertThat(created.getStatus()).isEqualTo(200);
    String item = ApiPaths.VAULT_ITEMS + "/" + body(created).path("id").asText();
    var session = signIn(owner.email(), PASSWORD);
    var sibling = signIn(owner.email(), PASSWORD);
    var stranger = accounts.register(UUID.randomUUID() + "@example.invalid", PASSWORD);
    var foreign = signIn(stranger.email(), PASSWORD);

    java.util.Map<String, java.util.function.Supplier<MockHttpServletRequestBuilder>> reads = new java.util.LinkedHashMap<>();
    reads.put("list", () -> get(ApiPaths.VAULT_ITEMS));
    reads.put("get", () -> get(item));
    reads.put("reveal", () -> post(item + "/reveal"));
    reads.put("overview", () -> get(ApiPaths.VAULT_OVERVIEW));
    reads.put("search", () -> post(ApiPaths.VAULT_SEARCH).contentType("application/json").content("{}"));
    String secret = null;
    for (var read : reads.entrySet()) {
      var ok = read(read.getValue(), session, session.csrf());
      assertThat(ok.getStatus()).as(read.getKey()).isEqualTo(200);
      if (read.getKey().equals("reveal")) {
        assertThat(ok.getHeader("Cache-Control")).isEqualTo("no-store");
        secret = body(ok).path("password").asText(null);
        assertThat(secret).as("revealed secret").isNotEmpty();
      }
      assertThat(ok.getHeaders("Set-Cookie")).as(read.getKey()).isEmpty();
      // CSRF is checked on every use: missing, another session's (same owner), another owner's, garbage.
      for (String csrf : new String[]{null, sibling.csrf(), foreign.csrf(), "synthetic-not-a-presentation"}) {
        var refused = read(read.getValue(), session, csrf);
        assertThat(refused.getStatus()).as(read.getKey() + " csrf=" + csrf).isEqualTo(403);
        if (secret != null)
          assertThat(refused.getContentAsString()).doesNotContain(secret);
      }
    }
    // Every cookie use must come from the configured origin; Fetch Metadata, when sent, must say same-origin.
    assertThat(send(
      post(item + "/reveal").header("Cookie", session.cookie()).header(BrowserCsrfComponents.HEADER, session.csrf()))
      .getStatus()).as("unsafe read without Origin").isEqualTo(403);
    assertThat(send(post(item + "/reveal").header("Origin", "null").header("Cookie", session.cookie())
      .header(BrowserCsrfComponents.HEADER, session.csrf())).getStatus()).as("null Origin").isEqualTo(403);
    for (String[] metadata : new String[][]{{"Sec-Fetch-Site", "cross-site"}, {"Sec-Fetch-Site", "same-site"},
      {"Sec-Fetch-Mode", "navigate"}, {"Sec-Fetch-Dest", "document"}, {"Sec-Fetch-User", "?1"}}) {
      var refused = send(get(ApiPaths.VAULT_ITEMS).header("Cookie", session.cookie())
        .header(BrowserCsrfComponents.HEADER, session.csrf()).header(metadata[0], metadata[1]));
      assertThat(refused.getStatus()).as(metadata[0] + ": " + metadata[1]).isEqualTo(403);
      assertThat(refused.getContentAsString()).isEqualTo("{\"error\":\"browser_request_forbidden\"}");
    }
    assertThat(send(
      get(ApiPaths.VAULT_ITEMS).header("Cookie", session.cookie()).header(BrowserCsrfComponents.HEADER, session.csrf())
        .header("Sec-Fetch-Site", "same-origin").header("Sec-Fetch-Mode", "cors").header("Sec-Fetch-Dest", "empty"))
      .getStatus()).as("browser fetch").isEqualTo(200);

    // Ownership is unchanged: another owner's cookie reaches only its own (empty) vault.
    assertThat(read(reads.get("get"), foreign, foreign.csrf()).getStatus()).isEqualTo(404);
    assertThat(read(reads.get("reveal"), foreign, foreign.csrf()).getStatus()).isEqualTo(404);
    assertThat(body(read(reads.get("list"), foreign, foreign.csrf())).size()).isZero();

    // /auth/** refuses any recognized cookie as ambiguous before authentication.
    for (String path : new String[]{ApiPaths.AUTH_LOGOUT_ALL, ApiPaths.AUTH_PASSWORD_CHANGE, ApiPaths.AUTH_ME})
      assertThat(send(post(path).header("Origin", ORIGIN).header("Cookie", session.cookie())
        .header(BrowserCsrfComponents.HEADER, session.csrf()).contentType("application/json").content("{}"))
        .getStatus()).as(path).isEqualTo(400);

    // Bearer behaviour is unchanged, and a cookie beside a bearer is ambiguous.
    assertThat(send(post(item + "/reveal").header("Authorization", bearer)).getStatus()).isEqualTo(200);
    assertThat(send(get(ApiPaths.VAULT_ITEMS).header("Authorization", bearer).header("Cookie", session.cookie())
      .header(BrowserCsrfComponents.HEADER, session.csrf())).getStatus()).isEqualTo(400);

    // An anonymous bootstrap cookie with its own CSRF is no Vault credential.
    var boot = send(control(post(ApiPaths.BROWSER_BOOTSTRAP)).content("{}"));
    var anonymous = new Signed(
      BrowserCredentialParser.BOOTSTRAP_COOKIE + "=" + cookie(boot, BrowserCredentialParser.BOOTSTRAP_COOKIE, "300"),
      body(boot).path("csrf").asText());
    assertThat(read(reads.get("list"), anonymous, anonymous.csrf()).getStatus()).isEqualTo(401);

    // After sign-out the session cookie is dead on every read; the sibling session still works.
    assertThat(send(control(post(ApiPaths.BROWSER_LOGOUT)).header("Cookie", session.cookie())
      .header(BrowserCsrfComponents.HEADER, session.csrf()).content("{}")).getStatus()).isEqualTo(204);
    for (var read : reads.entrySet())
      assertThat(read(read.getValue(), session, session.csrf()).getStatus()).as(read.getKey()).isEqualTo(401);
    assertThat(read(reads.get("list"), sibling, sibling.csrf()).getStatus()).isEqualTo(200);
  }

  private int itemCount(String bearer) throws Exception {
    return body(send(get(ApiPaths.VAULT_ITEMS).header("Authorization", bearer))).size();
  }

  private static MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder request, String body) {
    return request.contentType("application/json").content(body);
  }

  @Test
  void vaultWritesAcceptTheCookieOnlyWithCsrfAndOriginAndKeepOwnership() throws Exception {
    var owner = accounts.register(UUID.randomUUID() + "@example.invalid", PASSWORD);
    String bearer = "Bearer " + owner.token();
    var session = signIn(owner.email(), PASSWORD);
    var sibling = signIn(owner.email(), PASSWORD);
    var stranger = accounts.register(UUID.randomUUID() + "@example.invalid", PASSWORD);
    var foreign = signIn(stranger.email(), PASSWORD);
    String createBody = "{\"label\":\"Cookie write target\",\"username\":\"owner@example.invalid\",\"generate\":true}";

    // Create: every refused attempt leaves the vault untouched.
    for (String csrf : new String[]{null, sibling.csrf(), foreign.csrf(), "synthetic-not-a-presentation"})
      assertThat(read(() -> json(post(ApiPaths.VAULT_ITEMS), createBody), session, csrf).getStatus())
        .as("create csrf=" + csrf).isEqualTo(403);
    assertThat(send(json(post(ApiPaths.VAULT_ITEMS), createBody).header("Cookie", session.cookie())
      .header(BrowserCsrfComponents.HEADER, session.csrf())).getStatus()).as("create without Origin").isEqualTo(403);
    for (String origin : new String[]{"null", "https://attacker.example", "http://keynest.example"})
      assertThat(send(json(post(ApiPaths.VAULT_ITEMS), createBody).header("Origin", origin)
        .header("Cookie", session.cookie()).header(BrowserCsrfComponents.HEADER, session.csrf())).getStatus())
        .as("create Origin " + origin).isEqualTo(403);
    // A cross-site form can send neither the CSRF header nor JSON; with Fetch Metadata it is refused outright.
    assertThat(send(post(ApiPaths.VAULT_ITEMS).header("Origin", ORIGIN).header("Cookie", session.cookie())
      .header("Sec-Fetch-Site", "cross-site").header("Sec-Fetch-Mode", "navigate")
      .contentType("application/x-www-form-urlencoded").content("label=x")).getStatus()).isEqualTo(403);
    assertThat(itemCount(bearer)).isZero();

    var created = read(() -> json(post(ApiPaths.VAULT_ITEMS), createBody), session, session.csrf());
    assertThat(created.getStatus()).isEqualTo(200);
    assertThat(created.getHeader("Cache-Control")).isEqualTo("no-store");
    assertThat(created.getHeaders("Set-Cookie")).isEmpty();
    String item = ApiPaths.VAULT_ITEMS + "/" + body(created).path("id").asText();
    assertThat(itemCount(bearer)).isEqualTo(1);

    // Update: refused without a valid CSRF/Origin and for another owner; the label is unchanged by every refusal.
    String rename = "{\"label\":\"Renamed by cookie\"}";
    for (String csrf : new String[]{null, sibling.csrf(), foreign.csrf(), "synthetic-not-a-presentation"})
      assertThat(read(() -> json(put(item), rename), session, csrf).getStatus()).as("update csrf=" + csrf)
        .isEqualTo(403);
    for (String origin : new String[]{null, "null", "https://attacker.example", "http://keynest.example"}) {
      var attempt = json(put(item), rename).header("Cookie", session.cookie()).header(BrowserCsrfComponents.HEADER,
        session.csrf());
      if (origin != null)
        attempt.header("Origin", origin);
      assertThat(send(attempt).getStatus()).as("update Origin " + origin).isEqualTo(403);
    }
    // Cross-site Fetch Metadata alone refuses a write that carries a valid CSRF and Origin.
    assertThat(send(json(put(item), rename).header("Origin", ORIGIN).header("Cookie", session.cookie())
      .header(BrowserCsrfComponents.HEADER, session.csrf()).header("Sec-Fetch-Site", "cross-site")).getStatus())
      .isEqualTo(403);
    // Methods and shapes without a cookie-eligible route get no cookie authority.
    assertThat(send(json(patch(item), rename).header("Origin", ORIGIN).header("Cookie", session.cookie())
      .header(BrowserCsrfComponents.HEADER, session.csrf())).getStatus()).as("PATCH").isEqualTo(401);
    assertThat(send(delete(ApiPaths.VAULT_ITEMS).header("Origin", ORIGIN).header("Cookie", session.cookie())
      .header(BrowserCsrfComponents.HEADER, session.csrf())).getStatus()).as("collection DELETE").isEqualTo(401);
    assertThat(read(() -> json(put(item), rename), foreign, foreign.csrf()).getStatus()).isEqualTo(404);
    assertThat(body(send(get(item).header("Authorization", bearer))).path("label").asText())
      .isEqualTo("Cookie write target");
    var updated = read(() -> json(put(item), rename), session, session.csrf());
    assertThat(updated.getStatus()).isEqualTo(200);
    assertThat(updated.getHeaders("Set-Cookie")).isEmpty();
    assertThat(body(send(get(item).header("Authorization", bearer))).path("label").asText())
      .isEqualTo("Renamed by cookie");

    // Delete: same refusals; another owner's cookie cannot delete it.
    for (String csrf : new String[]{null, sibling.csrf(), foreign.csrf(), "synthetic-not-a-presentation"})
      assertThat(read(() -> delete(item), session, csrf).getStatus()).as("delete csrf=" + csrf).isEqualTo(403);
    for (String origin : new String[]{null, "null", "https://attacker.example", "http://keynest.example"}) {
      var attempt = delete(item).header("Cookie", session.cookie()).header(BrowserCsrfComponents.HEADER,
        session.csrf());
      if (origin != null)
        attempt.header("Origin", origin);
      assertThat(send(attempt).getStatus()).as("delete Origin " + origin).isEqualTo(403);
    }
    assertThat(read(() -> delete(item), foreign, foreign.csrf()).getStatus()).isEqualTo(404);
    assertThat(send(get(item).header("Authorization", bearer)).getStatus()).isEqualTo(200);

    // A cookie beside a bearer is ambiguous on writes too; an anonymous bootstrap cookie is no credential.
    assertThat(send(json(put(item), rename).header("Origin", ORIGIN).header("Authorization", bearer)
      .header("Cookie", session.cookie()).header(BrowserCsrfComponents.HEADER, session.csrf())).getStatus())
      .isEqualTo(400);
    var boot = send(control(post(ApiPaths.BROWSER_BOOTSTRAP)).content("{}"));
    var anonymous = new Signed(
      BrowserCredentialParser.BOOTSTRAP_COOKIE + "=" + cookie(boot, BrowserCredentialParser.BOOTSTRAP_COOKIE, "300"),
      body(boot).path("csrf").asText());
    assertThat(read(() -> delete(item), anonymous, anonymous.csrf()).getStatus()).isEqualTo(401);

    var deleted = read(() -> delete(item), session, session.csrf());
    assertThat(deleted.getStatus()).isEqualTo(200);
    assertThat(send(get(item).header("Authorization", bearer)).getStatus()).isEqualTo(404);

    // After sign-out the session cookie writes nothing; the sibling session still can.
    assertThat(send(control(post(ApiPaths.BROWSER_LOGOUT)).header("Cookie", session.cookie())
      .header(BrowserCsrfComponents.HEADER, session.csrf()).content("{}")).getStatus()).isEqualTo(204);
    assertThat(read(() -> json(post(ApiPaths.VAULT_ITEMS), createBody), session, session.csrf()).getStatus())
      .isEqualTo(401);
    assertThat(itemCount(bearer)).isZero();
    assertThat(read(() -> json(post(ApiPaths.VAULT_ITEMS), createBody), sibling, sibling.csrf()).getStatus())
      .isEqualTo(200);
  }

  @Test
  void batchDeleteUsesTheBrowserSessionWithAFreshPasswordCheckAndKeepsOwnership() throws Exception {
    var owner = accounts.register(UUID.randomUUID() + "@example.invalid", PASSWORD);
    String bearer = "Bearer " + owner.token();
    var stranger = accounts.register(UUID.randomUUID() + "@example.invalid", PASSWORD);
    String strangerBearer = "Bearer " + stranger.token();
    var ids = new java.util.ArrayList<String>();
    for (String label : new String[]{"Batch one", "Batch two", "Batch kept"})
      ids.add(body(send(json(post(ApiPaths.VAULT_ITEMS), "{\"label\":\"" + label + "\",\"generate\":true}")
        .header("Authorization", bearer))).path("id").asText());
    String theirs = body(send(json(post(ApiPaths.VAULT_ITEMS), "{\"label\":\"Theirs\",\"generate\":true}")
      .header("Authorization", strangerBearer))).path("id").asText();
    var session = signIn(owner.email(), PASSWORD);
    var sibling = signIn(owner.email(), PASSWORD);
    var foreign = signIn(stranger.email(), PASSWORD);
    java.util.function.BiFunction<List<String>, String, String> batch = (targets, password) -> {
      var node = JSON.createObjectNode();
      targets.forEach(node.putArray("itemIds")::add);
      return node.put("confirmCount", targets.size()).put("accountPassword", password).toString();
    };
    String two = batch.apply(ids.subList(0, 2), PASSWORD);

    // CSRF and Origin on every use; every refusal leaves both Vaults as they were.
    for (String csrf : new String[]{null, sibling.csrf(), foreign.csrf(), "synthetic-not-a-presentation"})
      assertThat(read(() -> json(post(ApiPaths.VAULT_BATCH_DELETE), two), session, csrf).getStatus())
        .as("batch csrf=" + csrf).isEqualTo(403);
    for (String origin : new String[]{null, "null", "https://attacker.example", "http://keynest.example"}) {
      var attempt = json(post(ApiPaths.VAULT_BATCH_DELETE), two).header("Cookie", session.cookie())
        .header(BrowserCsrfComponents.HEADER, session.csrf());
      if (origin != null)
        attempt.header("Origin", origin);
      assertThat(send(attempt).getStatus()).as("batch Origin " + origin).isEqualTo(403);
    }
    assertThat(
      send(json(post(ApiPaths.VAULT_BATCH_DELETE), two).header("Origin", ORIGIN).header("Authorization", bearer)
        .header("Cookie", session.cookie()).header(BrowserCsrfComponents.HEADER, session.csrf())).getStatus())
      .as("cookie beside bearer").isEqualTo(400);
    var reauth = read(
      () -> json(post(ApiPaths.VAULT_BATCH_DELETE), batch.apply(ids.subList(0, 2), "wrong synthetic password")),
      session, session.csrf());
    assertThat(reauth.getStatus()).isEqualTo(403);
    assertThat(body(reauth).path("code").asText()).isEqualTo("DELETE_REAUTH_FAILED");
    assertThat(reauth.getHeader("Cache-Control")).isEqualTo("no-store");
    var foreignAttempt = read(() -> json(post(ApiPaths.VAULT_BATCH_DELETE), two), foreign, foreign.csrf());
    assertThat(foreignAttempt.getStatus()).as("another owner").isEqualTo(404);
    assertThat(body(foreignAttempt).path("code").asText()).isEqualTo("DELETE_SELECTION_UNAVAILABLE");
    assertThat(read(() -> json(post(ApiPaths.VAULT_BATCH_DELETE), batch.apply(List.of(ids.get(0), theirs), PASSWORD)),
      session, session.csrf()).getStatus()).as("mixed owners").isEqualTo(404);
    assertThat(itemCount(bearer)).isEqualTo(3);
    assertThat(itemCount(strangerBearer)).isEqualTo(1);

    var deleted = read(() -> json(post(ApiPaths.VAULT_BATCH_DELETE), two), session, session.csrf());
    assertThat(deleted.getStatus()).isEqualTo(200);
    assertThat(deleted.getHeader("Cache-Control")).isEqualTo("no-store");
    assertThat(deleted.getHeaders("Set-Cookie")).isEmpty();
    assertThat(body(deleted).path("deletedCount").asInt()).isEqualTo(2);
    secretFree(deleted, PASSWORD);
    assertThat(itemCount(bearer)).isEqualTo(1);
    assertThat(itemCount(strangerBearer)).isEqualTo(1);

    // After sign-out the session cookie deletes nothing; the sibling session still can.
    assertThat(send(control(post(ApiPaths.BROWSER_LOGOUT)).header("Cookie", session.cookie())
      .header(BrowserCsrfComponents.HEADER, session.csrf()).content("{}")).getStatus()).isEqualTo(204);
    String last = batch.apply(List.of(ids.get(2)), PASSWORD);
    assertThat(read(() -> json(post(ApiPaths.VAULT_BATCH_DELETE), last), session, session.csrf()).getStatus())
      .isEqualTo(401);
    assertThat(itemCount(bearer)).isEqualTo(1);
    assertThat(read(() -> json(post(ApiPaths.VAULT_BATCH_DELETE), last), sibling, sibling.csrf()).getStatus())
      .isEqualTo(200);
    assertThat(itemCount(bearer)).isZero();
  }

  @Test
  void vaultHealthUsesTheBrowserSessionWithCsrfAndReportsOnlyTheOwnersItems() throws Exception {
    var owner = accounts.register(UUID.randomUUID() + "@example.invalid", PASSWORD);
    String bearer = "Bearer " + owner.token();
    var stranger = accounts.register(UUID.randomUUID() + "@example.invalid", PASSWORD);
    String mine = body(send(json(post(ApiPaths.VAULT_ITEMS), "{\"label\":\"Health mine\",\"generate\":true}")
      .header("Authorization", bearer))).path("id").asText();
    String theirs = body(send(json(post(ApiPaths.VAULT_ITEMS), "{\"label\":\"Health theirs\",\"generate\":true}")
      .header("Authorization", "Bearer " + stranger.token()))).path("id").asText();
    var session = signIn(owner.email(), PASSWORD);
    var foreign = signIn(stranger.email(), PASSWORD);

    // CSRF and Origin on every use, as every browser POST.
    for (String csrf : new String[]{null, foreign.csrf(), "synthetic-not-a-presentation"})
      assertThat(read(() -> post(ApiPaths.VAULT_HEALTH), session, csrf).getStatus()).as("health csrf=" + csrf)
        .isEqualTo(403);
    for (String origin : new String[]{null, "null", "https://attacker.example"}) {
      var attempt = post(ApiPaths.VAULT_HEALTH).header("Cookie", session.cookie()).header(BrowserCsrfComponents.HEADER,
        session.csrf());
      if (origin != null)
        attempt.header("Origin", origin);
      assertThat(send(attempt).getStatus()).as("health Origin " + origin).isEqualTo(403);
    }

    var report = read(() -> post(ApiPaths.VAULT_HEALTH), session, session.csrf());
    assertThat(report.getStatus()).isEqualTo(200);
    assertThat(report.getHeaders("Set-Cookie")).isEmpty();
    secretFree(report, PASSWORD);
    assertThat(body(report).path("checkedCount").asInt()).isEqualTo(1);
    assertThat(report.getContentAsString()).doesNotContain(theirs);
    var theirReport = read(() -> post(ApiPaths.VAULT_HEALTH), foreign, foreign.csrf());
    assertThat(theirReport.getStatus()).isEqualTo(200);
    assertThat(theirReport.getContentAsString()).doesNotContain(mine);

    // After sign-out the session cookie gets no report.
    assertThat(send(control(post(ApiPaths.BROWSER_LOGOUT)).header("Cookie", session.cookie())
      .header(BrowserCsrfComponents.HEADER, session.csrf()).content("{}")).getStatus()).isEqualTo(204);
    var after = read(() -> post(ApiPaths.VAULT_HEALTH), session, session.csrf());
    assertThat(after.getStatus()).isEqualTo(401);
    assertThat(after.getHeader("Cache-Control")).isEqualTo("no-store");
  }

  @Test
  void policyToolsUseTheBrowserOwnerOnlyWhenCsrfIsSent() throws Exception {
    var owner = accounts.register(UUID.randomUUID() + "@example.invalid", PASSWORD);
    String custom = """
      {"mode":"custom","rules":{
        "minLength":8,"maxLength":128,"minCategories":1,
        "requireUpper":false,"requireLower":false,"requireDigit":false,"requireSymbol":false,
        "excludeAmbiguous":false,"forbidWhitespace":false,"forbidUsernameSubstring":false,
        "bannedSubstrings":[],"bannedRegexes":[]
      }}
      """;
    var configured = send(
      json(put("/api/v1/account/password-policy"), custom).header("Authorization", "Bearer " + owner.token()));
    assertThat(configured.getStatus()).isEqualTo(200);
    String policy = body(configured).path("id").asText();
    assertThat(policy).isNotEqualTo("keynest.default.v1");
    var session = signIn(owner.email(), PASSWORD);
    var stranger = accounts.register(UUID.randomUUID() + "@example.invalid", PASSWORD);
    var foreign = signIn(stranger.email(), PASSWORD);

    // With its CSRF the cookie selects the owner's policy on all three tools.
    var owned = read(() -> get(ApiPaths.TOOLS_POLICY), session, session.csrf());
    assertThat(owned.getStatus()).isEqualTo(200);
    assertThat(body(owned).path("id").asText()).isEqualTo(policy);
    assertThat(owned.getHeader("Cache-Control")).isEqualTo("no-store");
    assertThat(owned.getHeaders("Set-Cookie")).isEmpty();
    assertThat(body(read(() -> post(ApiPaths.TOOLS_GENERATE), session, session.csrf())).path("policyId").asText())
      .isEqualTo(policy);
    var valid = read(() -> json(post(ApiPaths.TOOLS_VALIDATE), "{\"password\":\"aabbccdd\"}"), session, session.csrf());
    assertThat(body(valid).path("valid").asBoolean()).isTrue();
    assertThat(body(valid).path("policyId").asText()).isEqualTo(policy);
    // Another owner's session gets its own (default) policy; a cookie alone stays anonymous, as before.
    assertThat(body(read(() -> get(ApiPaths.TOOLS_POLICY), foreign, foreign.csrf())).path("id").asText())
      .isEqualTo("keynest.default.v1");
    assertThat(body(read(() -> get(ApiPaths.TOOLS_POLICY), session, null)).path("id").asText())
      .isEqualTo("keynest.default.v1");
    assertThat(body(send(get(ApiPaths.TOOLS_POLICY))).path("id").asText()).isEqualTo("keynest.default.v1");
    // A presented but wrong CSRF value, or a wrong or missing Origin, is refused rather than silently downgraded.
    java.util.Map<String, java.util.function.Supplier<MockHttpServletRequestBuilder>> tools = new java.util.LinkedHashMap<>();
    tools.put("policy", () -> get(ApiPaths.TOOLS_POLICY));
    tools.put("validate", () -> json(post(ApiPaths.TOOLS_VALIDATE), "{\"password\":\"aabbccdd\"}"));
    tools.put("generate", () -> post(ApiPaths.TOOLS_GENERATE));
    for (var tool : tools.entrySet()) {
      for (String csrf : new String[]{foreign.csrf(), "synthetic-not-a-presentation"})
        assertThat(read(tool.getValue(), session, csrf).getStatus()).as(tool.getKey() + " csrf=" + csrf).isEqualTo(403);
      assertThat(send(tool.getValue().get().header("Origin", "https://attacker.example")
        .header("Cookie", session.cookie()).header(BrowserCsrfComponents.HEADER, session.csrf())).getStatus())
        .as(tool.getKey() + " hostile Origin").isEqualTo(403);
    }
    for (String tool : new String[]{"validate", "generate"})
      assertThat(send(
        tools.get(tool).get().header("Cookie", session.cookie()).header(BrowserCsrfComponents.HEADER, session.csrf()))
        .getStatus()).as(tool + " without Origin").isEqualTo(403);
    // The CSRF header without a live session stays anonymous: no cookie, a bootstrap cookie, a signed-out session.
    assertThat(
      body(send(get(ApiPaths.TOOLS_POLICY).header(BrowserCsrfComponents.HEADER, session.csrf()))).path("id").asText())
      .as("no cookie").isEqualTo("keynest.default.v1");
    var boot = send(control(post(ApiPaths.BROWSER_BOOTSTRAP)).content("{}"));
    var anonymous = new Signed(
      BrowserCredentialParser.BOOTSTRAP_COOKIE + "=" + cookie(boot, BrowserCredentialParser.BOOTSTRAP_COOKIE, "300"),
      body(boot).path("csrf").asText());
    assertThat(body(read(() -> post(ApiPaths.TOOLS_GENERATE), anonymous, anonymous.csrf())).path("policyId").asText())
      .as("bootstrap cookie").isEqualTo("keynest.default.v1");
    assertThat(send(control(post(ApiPaths.BROWSER_LOGOUT)).header("Cookie", session.cookie())
      .header(BrowserCsrfComponents.HEADER, session.csrf()).content("{}")).getStatus()).isEqualTo(204);
    for (var tool : tools.entrySet()) {
      var after = read(tool.getValue(), session, session.csrf());
      assertThat(after.getStatus()).as(tool.getKey() + " after sign-out").isEqualTo(200);
      assertThat(body(after).path(tool.getKey().equals("policy") ? "id" : "policyId").asText())
        .as(tool.getKey() + " after sign-out").isEqualTo("keynest.default.v1");
    }
  }

  private static final String BACKUP_PHRASE = "Synthetic browser backup phrase 42";

  @Test
  void exportAndRestoreUseTheBrowserSessionWithFreshChecksAndSessionBoundPlans() throws Exception {
    var owner = accounts.register(UUID.randomUUID() + "@example.invalid", PASSWORD);
    String bearer = "Bearer " + owner.token();
    var created = send(json(post(ApiPaths.VAULT_ITEMS), "{\"label\":\"Export target\",\"generate\":true}")
      .header("Authorization", bearer));
    assertThat(created.getStatus()).isEqualTo(200);
    String item = ApiPaths.VAULT_ITEMS + "/" + body(created).path("id").asText();
    String secret = body(send(post(item + "/reveal").header("Authorization", bearer))).path("password").asText();
    var session = signIn(owner.email(), PASSWORD);
    var sibling = signIn(owner.email(), PASSWORD);
    var stranger = accounts.register(UUID.randomUUID() + "@example.invalid", PASSWORD);
    var foreign = signIn(stranger.email(), PASSWORD);
    String all = "{\"destination\":\"keynest\",\"scope\":\"all\"}";

    // Export preview: CSRF and Origin on every use; another owner previews only its own (empty) Vault.
    for (String csrf : new String[]{null, sibling.csrf(), foreign.csrf(), "synthetic-not-a-presentation"})
      assertThat(read(() -> json(post(ApiPaths.VAULT_EXPORT_PREVIEW), all), session, csrf).getStatus())
        .as("preview csrf=" + csrf).isEqualTo(403);
    assertThat(send(json(post(ApiPaths.VAULT_EXPORT_PREVIEW), all).header("Cookie", session.cookie())
      .header(BrowserCsrfComponents.HEADER, session.csrf())).getStatus()).as("preview without Origin").isEqualTo(403);
    assertThat(read(() -> json(post(ApiPaths.VAULT_EXPORT_PREVIEW), all), foreign, foreign.csrf()).getStatus())
      .isEqualTo(422);
    var preview = read(() -> json(post(ApiPaths.VAULT_EXPORT_PREVIEW), all), session, session.csrf());
    assertThat(preview.getStatus()).isEqualTo(200);
    assertThat(preview.getHeader("Cache-Control")).isEqualTo("no-store");
    String snapshot = body(preview).path("snapshot").asText();

    // Download re-proves the account password for this exact session.
    java.util.function.Function<String, String> download = password -> JSON.createObjectNode()
      .put("destination", "keynest").put("scope", "all").put("snapshot", snapshot).put("accountPassword", password)
      .put("backupPassphrase", BACKUP_PHRASE).toString();
    var wrong = read(() -> json(post(ApiPaths.VAULT_EXPORT_DOWNLOAD), download.apply("wrong synthetic password")),
      session, session.csrf());
    assertThat(wrong.getStatus()).isEqualTo(403);
    assertThat(body(wrong).path("code").asText()).isEqualTo("EXPORT_REAUTH_FAILED");
    assertThat(
      read(() -> json(post(ApiPaths.VAULT_EXPORT_DOWNLOAD), download.apply(PASSWORD)), session, null).getStatus())
      .isEqualTo(403);
    var file = read(() -> json(post(ApiPaths.VAULT_EXPORT_DOWNLOAD), download.apply(PASSWORD)), session,
      session.csrf());
    assertThat(file.getStatus()).isEqualTo(200);
    assertThat(file.getHeader("Content-Disposition")).contains("keynest-vault.keynest");
    assertThat(file.getHeader("Cache-Control")).isEqualTo("no-store");
    assertThat(file.getHeaders("Set-Cookie")).isEmpty();
    byte[] backup = file.getContentAsByteArray();
    assertThat(new String(backup, java.nio.charset.StandardCharsets.ISO_8859_1)).doesNotContain(secret);
    String encoded = java.util.Base64.getEncoder().encodeToString(backup);

    // Remove the item with the bearer, then restore it through the browser session.
    assertThat(send(delete(item).header("Authorization", bearer)).getStatus()).isEqualTo(200);
    String restoreBody = JSON.createObjectNode().put("file", encoded).put("backupPassphrase", BACKUP_PHRASE).toString();
    for (String csrf : new String[]{null, sibling.csrf(), foreign.csrf()})
      assertThat(read(() -> json(post(ApiPaths.VAULT_RESTORE_PREVIEW), restoreBody), session, csrf).getStatus())
        .as("restore preview csrf=" + csrf).isEqualTo(403);
    var ticket = read(() -> json(post(ApiPaths.VAULT_RESTORE_PREVIEW), restoreBody), session, session.csrf());
    assertThat(ticket.getStatus()).isEqualTo(200);
    String plan = body(ticket).path("planId").asText();
    java.util.function.BiFunction<String, String, String> apply = (planId, password) -> JSON.createObjectNode()
      .put("file", encoded).put("backupPassphrase", BACKUP_PHRASE).put("accountPassword", password)
      .put("planId", planId).toString();

    // The plan is bound to the session that previewed it: the same owner's sibling session or bearer cannot use it.
    assertThat(
      read(() -> json(post(ApiPaths.VAULT_RESTORE_APPLY), apply.apply(plan, PASSWORD)), sibling, sibling.csrf())
        .getStatus())
      .as("sibling session").isEqualTo(409);
    assertThat(
      send(json(post(ApiPaths.VAULT_RESTORE_APPLY), apply.apply(plan, PASSWORD)).header("Authorization", bearer))
        .getStatus())
      .as("bearer").isEqualTo(409);
    assertThat(
      read(() -> json(post(ApiPaths.VAULT_RESTORE_APPLY), apply.apply(plan, PASSWORD)), foreign, foreign.csrf())
        .getStatus())
      .as("another owner").isEqualTo(409);
    var reauth = read(() -> json(post(ApiPaths.VAULT_RESTORE_APPLY), apply.apply(plan, "wrong synthetic password")),
      session, session.csrf());
    assertThat(reauth.getStatus()).isEqualTo(403);
    assertThat(body(reauth).path("code").asText()).isEqualTo("RESTORE_REAUTH_FAILED");
    assertThat(itemCount(bearer)).isZero();
    var restored = read(() -> json(post(ApiPaths.VAULT_RESTORE_APPLY), apply.apply(plan, PASSWORD)), session,
      session.csrf());
    assertThat(restored.getStatus()).isEqualTo(200);
    assertThat(itemCount(bearer)).isEqualTo(1);
    assertThat(
      read(() -> json(post(ApiPaths.VAULT_RESTORE_APPLY), apply.apply(plan, PASSWORD)), session, session.csrf())
        .getStatus())
      .as("a plan is single use").isEqualTo(409);
    String back = body(send(get(ApiPaths.VAULT_ITEMS).header("Authorization", bearer))).path(0).path("id").asText();
    assertThat(body(send(post(ApiPaths.VAULT_ITEMS + "/" + back + "/reveal").header("Authorization", bearer)))
      .path("password").asText()).isEqualTo(secret);

    // Origin is required on every export/restore step, and a cookie beside a bearer is ambiguous (400).
    java.util.Map<String, java.util.function.Supplier<MockHttpServletRequestBuilder>> steps = new java.util.LinkedHashMap<>();
    steps.put("export preview", () -> json(post(ApiPaths.VAULT_EXPORT_PREVIEW), all));
    steps.put("export download", () -> json(post(ApiPaths.VAULT_EXPORT_DOWNLOAD), download.apply(PASSWORD)));
    steps.put("restore preview", () -> json(post(ApiPaths.VAULT_RESTORE_PREVIEW), restoreBody));
    steps.put("restore apply", () -> json(post(ApiPaths.VAULT_RESTORE_APPLY), apply.apply(plan, PASSWORD)));
    for (var step : steps.entrySet()) {
      for (String origin : new String[]{null, "https://attacker.example"}) {
        var attempt = step.getValue().get().header("Cookie", session.cookie()).header(BrowserCsrfComponents.HEADER,
          session.csrf());
        if (origin != null)
          attempt.header("Origin", origin);
        assertThat(send(attempt).getStatus()).as(step.getKey() + " Origin " + origin).isEqualTo(403);
      }
      assertThat(send(step.getValue().get().header("Origin", ORIGIN).header("Authorization", bearer)
        .header("Cookie", session.cookie()).header(BrowserCsrfComponents.HEADER, session.csrf())).getStatus())
        .as(step.getKey() + " cookie and bearer").isEqualTo(400);
    }

    // A plan issued to a session that is then signed out cannot be applied; neither can a new preview.
    assertThat(send(delete(ApiPaths.VAULT_ITEMS + "/" + back).header("Authorization", bearer)).getStatus())
      .isEqualTo(200);
    String orphan = body(read(() -> json(post(ApiPaths.VAULT_RESTORE_PREVIEW), restoreBody), session, session.csrf()))
      .path("planId").asText();
    assertThat(send(control(post(ApiPaths.BROWSER_LOGOUT)).header("Cookie", session.cookie())
      .header(BrowserCsrfComponents.HEADER, session.csrf()).content("{}")).getStatus()).isEqualTo(204);
    assertThat(
      read(() -> json(post(ApiPaths.VAULT_RESTORE_APPLY), apply.apply(orphan, PASSWORD)), session, session.csrf())
        .getStatus())
      .isEqualTo(401);
    assertThat(read(() -> json(post(ApiPaths.VAULT_EXPORT_PREVIEW), all), session, session.csrf()).getStatus())
      .isEqualTo(401);
    // A download with a snapshot previewed before sign-out is refused too.
    assertThat(read(() -> json(post(ApiPaths.VAULT_EXPORT_DOWNLOAD), download.apply(PASSWORD)), session, session.csrf())
      .getStatus()).isEqualTo(401);
    assertThat(itemCount(bearer)).isZero();

    // A password change after the preview: the previewing session's plan can no longer be applied.
    String pending = body(read(() -> json(post(ApiPaths.VAULT_RESTORE_PREVIEW), restoreBody), sibling, sibling.csrf()))
      .path("planId").asText();
    String next = "Synthetic replacement passphrase!43";
    assertThat(send(json(post(ApiPaths.AUTH_PASSWORD_CHANGE),
      JSON.createObjectNode().put("currentPassword", PASSWORD).put("newPassword", next).toString())
      .header("Authorization", bearer)).getStatus()).isEqualTo(200);
    // The password change revokes the owner's other sessions, so central authentication refuses the stale plan first
    // (401); the credential half of the plan binding is defence in depth (VaultRestorePlansTest).
    for (String password : new String[]{PASSWORD, next})
      assertThat(
        read(() -> json(post(ApiPaths.VAULT_RESTORE_APPLY), apply.apply(pending, password)), sibling, sibling.csrf())
          .getStatus())
        .as("after password change, " + (password.equals(next) ? "new" : "old")).isEqualTo(401);
    var fresh = signIn(owner.email(), next);
    var listed = read(() -> get(ApiPaths.VAULT_ITEMS), fresh, fresh.csrf());
    assertThat(listed.getStatus()).isEqualTo(200);
    assertThat(body(listed).size()).as("nothing restored").isZero();
  }

  @Test
  void accountPolicyAndAiExplanationUseTheBrowserSession() throws Exception {
    var owner = accounts.register(UUID.randomUUID() + "@example.invalid", PASSWORD);
    String bearer = "Bearer " + owner.token();
    var session = signIn(owner.email(), PASSWORD);
    var sibling = signIn(owner.email(), PASSWORD);
    var stranger = accounts.register(UUID.randomUUID() + "@example.invalid", PASSWORD);
    var foreign = signIn(stranger.email(), PASSWORD);
    String custom = """
      {"mode":"custom","rules":{
        "minLength":9,"maxLength":128,"minCategories":1,
        "requireUpper":false,"requireLower":false,"requireDigit":false,"requireSymbol":false,
        "excludeAmbiguous":false,"forbidWhitespace":false,"forbidUsernameSubstring":false,
        "bannedSubstrings":[],"bannedRegexes":[]
      }}
      """;

    // Read: CSRF on every use, no-store, own account only.
    for (String csrf : new String[]{null, foreign.csrf(), "synthetic-not-a-presentation"})
      assertThat(read(() -> get(ApiPaths.ACCOUNT_PASSWORD_POLICY), session, csrf).getStatus()).as("read csrf=" + csrf)
        .isEqualTo(403);
    var before = read(() -> get(ApiPaths.ACCOUNT_PASSWORD_POLICY), session, session.csrf());
    assertThat(before.getStatus()).isEqualTo(200);
    assertThat(before.getHeader("Cache-Control")).contains("no-store");
    assertThat(before.getHeaders("Set-Cookie")).isEmpty();
    assertThat(body(before).path("id").asText()).isEqualTo("keynest.default.v1");

    // Update: CSRF and Origin refusals change nothing.
    for (String csrf : new String[]{null, sibling.csrf(), foreign.csrf(), "synthetic-not-a-presentation"})
      assertThat(read(() -> json(put(ApiPaths.ACCOUNT_PASSWORD_POLICY), custom), session, csrf).getStatus())
        .as("update csrf=" + csrf).isEqualTo(403);
    for (String origin : new String[]{null, "null", "https://attacker.example", "http://keynest.example"}) {
      var attempt = json(put(ApiPaths.ACCOUNT_PASSWORD_POLICY), custom).header("Cookie", session.cookie())
        .header(BrowserCsrfComponents.HEADER, session.csrf());
      if (origin != null)
        attempt.header("Origin", origin);
      assertThat(send(attempt).getStatus()).as("update Origin " + origin).isEqualTo(403);
    }
    assertThat(body(send(get(ApiPaths.ACCOUNT_PASSWORD_POLICY).header("Authorization", bearer))).path("id").asText())
      .isEqualTo("keynest.default.v1");
    var updated = read(() -> json(put(ApiPaths.ACCOUNT_PASSWORD_POLICY), custom), session, session.csrf());
    assertThat(updated.getStatus()).isEqualTo(200);
    assertThat(updated.getHeaders("Set-Cookie")).isEmpty();
    String policy = body(updated).path("id").asText();
    assertThat(policy).isNotEqualTo("keynest.default.v1");
    // The same owner sees it everywhere; another owner does not.
    assertThat(body(send(get(ApiPaths.ACCOUNT_PASSWORD_POLICY).header("Authorization", bearer))).path("id").asText())
      .isEqualTo(policy);
    assertThat(body(read(() -> get(ApiPaths.TOOLS_POLICY), sibling, sibling.csrf())).path("id").asText())
      .isEqualTo(policy);
    assertThat(body(read(() -> get(ApiPaths.ACCOUNT_PASSWORD_POLICY), foreign, foreign.csrf())).path("id").asText())
      .isEqualTo("keynest.default.v1");
    assertThat(
      send(json(put(ApiPaths.ACCOUNT_PASSWORD_POLICY), custom).header("Origin", ORIGIN).header("Authorization", bearer)
        .header("Cookie", session.cookie()).header(BrowserCsrfComponents.HEADER, session.csrf())).getStatus())
      .as("cookie and bearer").isEqualTo(400);

    // AI explanation: the cookie owner gets exactly what the bearer gets; refusals happen before the body is read.
    String explain = "{\"providerId\":\"synthetic\",\"policyId\":\"" + policy + "\"}";
    int bearerStatus = send(json(post(ApiPaths.AI_EXPLAIN), explain).header("Authorization", bearer)).getStatus();
    assertThat(read(() -> json(post(ApiPaths.AI_EXPLAIN), explain), session, session.csrf()).getStatus())
      .isEqualTo(bearerStatus).isNotEqualTo(401);
    for (String csrf : new String[]{null, foreign.csrf()})
      assertThat(read(() -> json(post(ApiPaths.AI_EXPLAIN), explain), session, csrf).getStatus())
        .as("explain csrf=" + csrf).isEqualTo(403);
    assertThat(send(json(post(ApiPaths.AI_EXPLAIN), explain).header("Origin", "https://attacker.example")
      .header("Cookie", session.cookie()).header(BrowserCsrfComponents.HEADER, session.csrf())).getStatus())
      .isEqualTo(403);

    // Refusals happen before the body is read: an oversized non-JSON body without CSRF is still a 403, not 400/413.
    assertThat(send(post(ApiPaths.AI_EXPLAIN).header("Origin", ORIGIN).header("Cookie", session.cookie())
      .contentType("text/plain").content("x".repeat(9000))).getStatus()).isEqualTo(403);
    for (String csrf : new String[]{sibling.csrf(), "synthetic-not-a-presentation"})
      assertThat(read(() -> json(post(ApiPaths.AI_EXPLAIN), explain), session, csrf).getStatus())
        .as("explain csrf=" + csrf).isEqualTo(403);
    for (String origin : new String[]{null, "null", "http://keynest.example"}) {
      var attempt = json(post(ApiPaths.AI_EXPLAIN), explain).header("Cookie", session.cookie())
        .header(BrowserCsrfComponents.HEADER, session.csrf());
      if (origin != null)
        attempt.header("Origin", origin);
      assertThat(send(attempt).getStatus()).as("explain Origin " + origin).isEqualTo(403);
    }

    // After sign-out the cookie reads and changes nothing.
    assertThat(send(control(post(ApiPaths.BROWSER_LOGOUT)).header("Cookie", session.cookie())
      .header(BrowserCsrfComponents.HEADER, session.csrf()).content("{}")).getStatus()).isEqualTo(204);
    assertThat(read(() -> get(ApiPaths.ACCOUNT_PASSWORD_POLICY), session, session.csrf()).getStatus()).isEqualTo(401);
    assertThat(
      read(() -> json(put(ApiPaths.ACCOUNT_PASSWORD_POLICY), "{\"mode\":\"default\"}"), session, session.csrf())
        .getStatus())
      .isEqualTo(401);
    assertThat(read(() -> json(post(ApiPaths.AI_EXPLAIN), explain), session, session.csrf()).getStatus())
      .isEqualTo(401);
    assertThat(body(send(get(ApiPaths.ACCOUNT_PASSWORD_POLICY).header("Authorization", bearer))).path("id").asText())
      .isEqualTo(policy);
  }

  private MockHttpServletResponse lifecycle(String path, Signed session, String csrf, String origin, String body)
    throws Exception {
    var request = post(path).header("X-Keynest-Browser", "1").contentType("application/json").content(body)
      .header("Cookie", session.cookie());
    if (csrf != null)
      request.header(BrowserCsrfComponents.HEADER, csrf);
    if (origin != null)
      request.header("Origin", origin);
    return send(request);
  }

  private int bearerMe(String token) throws Exception {
    return send(post(ApiPaths.AUTH_ME).header("Authorization", "Bearer " + token)).getStatus();
  }

  private int loginStatus(String email, String password) throws Exception {
    var boot = send(control(post(ApiPaths.BROWSER_BOOTSTRAP)).content("{}"));
    String bootCookie = BrowserCredentialParser.BOOTSTRAP_COOKIE + "="
      + cookie(boot, BrowserCredentialParser.BOOTSTRAP_COOKIE, "300");
    return send(control(post(ApiPaths.BROWSER_LOGIN)).header("Cookie", bootCookie)
      .header(BrowserCsrfComponents.HEADER, body(boot).path("csrf").asText())
      .content(JSON.createObjectNode().put("email", email).put("password", password).toString())).getStatus();
  }

  /** ADR-0033 §2: guessing the password from a session is slowed down like sign-in, over every route. */
  @Test
  void wrongPasswordsInASessionSlowEveryPasswordStepOfThatSessionOnly() throws Exception {
    var owner = accounts.register(UUID.randomUUID() + "@example.invalid", PASSWORD);
    var session = signIn(owner.email(), PASSWORD);
    var sibling = signIn(owner.email(), PASSWORD);
    String right = JSON.createObjectNode().put("currentPassword", PASSWORD).toString();
    String wrong = "{\"currentPassword\":\"wrong synthetic password\"}";
    String delete = "{\"itemIds\":[\"" + UUID.randomUUID() + "\"],\"confirmCount\":1,\"accountPassword\":\"%s\"}";
    // Failed sign-ins from outside don't use this budget up.
    for (int i = 0; i < 5; i++)
      assertThat(loginStatus(owner.email(), "wrong synthetic password")).isEqualTo(401);
    assertThat(lifecycle(ApiPaths.BROWSER_UNLOCK, session, session.csrf(), ORIGIN, right).getStatus()).isEqualTo(204);
    for (int i = 0; i < 4; i++)
      assertThat(lifecycle(ApiPaths.BROWSER_UNLOCK, session, session.csrf(), ORIGIN, wrong).getStatus()).isEqualTo(403);
    // The right password clears it.
    assertThat(lifecycle(ApiPaths.BROWSER_UNLOCK, session, session.csrf(), ORIGIN, right).getStatus()).isEqualTo(204);
    for (int i = 0; i < 2; i++) {
      assertThat(lifecycle(ApiPaths.BROWSER_UNLOCK, session, session.csrf(), ORIGIN, wrong).getStatus()).isEqualTo(403);
      assertThat(lifecycle(ApiPaths.BROWSER_LOGOUT_ALL, session, session.csrf(), ORIGIN, wrong).getStatus())
        .isEqualTo(403);
    }
    assertThat(lifecycle(ApiPaths.VAULT_BATCH_DELETE, session, session.csrf(), ORIGIN,
      delete.formatted("wrong synthetic password")).getStatus()).isEqualTo(403);
    // Now the right password isn't checked either, on any route.
    for (var step : List.of(lifecycle(ApiPaths.BROWSER_UNLOCK, session, session.csrf(), ORIGIN, right),
      lifecycle(ApiPaths.BROWSER_LOGOUT_ALL, session, session.csrf(), ORIGIN, right))) {
      assertThat(step.getStatus()).isEqualTo(429);
      assertThat(body(step).path("error").asText()).isEqualTo("browser_rate_limited");
      assertThat(Integer.parseInt(step.getHeader("Retry-After"))).isBetween(1, 30);
    }
    var deletion = lifecycle(ApiPaths.VAULT_BATCH_DELETE, session, session.csrf(), ORIGIN, delete.formatted(PASSWORD));
    assertThat(deletion.getStatus()).isEqualTo(429);
    assertThat(body(deletion).path("code").asText()).isEqualTo("RATE_LIMITED");
    assertThat(Integer.parseInt(deletion.getHeader("Retry-After"))).isBetween(1, 30);
    // Everything else in the session keeps working.
    assertThat(discover(session)).isEqualTo(200);
    // The cooldown ends.
    new org.springframework.jdbc.core.JdbcTemplate(data)
      .update("UPDATE login_budgets SET cooldown_until = CURRENT_TIMESTAMP WHERE cooldown_until IS NOT NULL");
    assertThat(lifecycle(ApiPaths.BROWSER_UNLOCK, session, session.csrf(), ORIGIN, right).getStatus()).isEqualTo(204);
    // Someone guessing from a stolen session can't keep the owner's other sessions from ending it.
    for (int i = 0; i < 5; i++)
      assertThat(lifecycle(ApiPaths.BROWSER_UNLOCK, session, session.csrf(), ORIGIN, wrong).getStatus()).isEqualTo(403);
    assertThat(lifecycle(ApiPaths.BROWSER_LOGOUT_ALL, sibling, sibling.csrf(), ORIGIN, right).getStatus())
      .isEqualTo(204);
    assertThat(discover(session)).isEqualTo(401);
  }

  @Test
  void logoutAllRevokesEverySessionOnlyWithCsrfOriginAndThePassword() throws Exception {
    var owner = accounts.register(UUID.randomUUID() + "@example.invalid", PASSWORD);
    var session = signIn(owner.email(), PASSWORD);
    var sibling = signIn(owner.email(), PASSWORD);
    var stranger = accounts.register(UUID.randomUUID() + "@example.invalid", PASSWORD);
    var foreign = signIn(stranger.email(), PASSWORD);
    String proof = JSON.createObjectNode().put("currentPassword", PASSWORD).toString();

    // Every refusal leaves every session live.
    for (String csrf : new String[]{null, sibling.csrf(), foreign.csrf(), "synthetic-not-a-presentation"})
      assertThat(lifecycle(ApiPaths.BROWSER_LOGOUT_ALL, session, csrf, ORIGIN, proof).getStatus()).as("csrf=" + csrf)
        .isEqualTo(403);
    for (String origin : new String[]{null, "null", "https://attacker.example", "http://keynest.example"})
      assertThat(lifecycle(ApiPaths.BROWSER_LOGOUT_ALL, session, session.csrf(), origin, proof).getStatus())
        .as("Origin " + origin).isEqualTo(403);
    var wrong = lifecycle(ApiPaths.BROWSER_LOGOUT_ALL, session, session.csrf(), ORIGIN,
      "{\"currentPassword\":\"wrong synthetic password\"}");
    assertThat(wrong.getStatus()).isEqualTo(403);
    assertThat(body(wrong).path("error").asText()).isEqualTo("browser_password_incorrect");
    assertThat(wrong.getContentAsString()).doesNotContain("wrong synthetic password");
    for (String bad : new String[]{"{}", "{\"currentPassword\":\"\"}", "{\"currentPassword\":1}",
      "{\"currentPassword\":\"x\",\"extra\":1}"})
      assertThat(lifecycle(ApiPaths.BROWSER_LOGOUT_ALL, session, session.csrf(), ORIGIN, bad).getStatus()).as(bad)
        .isEqualTo(400);
    assertThat(send(post(ApiPaths.BROWSER_LOGOUT_ALL).header("Origin", ORIGIN).header("X-Keynest-Browser", "1")
      .contentType("application/json").content(proof).header("Authorization", "Bearer " + owner.token())
      .header("Cookie", session.cookie()).header(BrowserCsrfComponents.HEADER, session.csrf())).getStatus())
      .as("cookie and bearer").isEqualTo(400);
    assertThat(discover(session)).isEqualTo(200);
    assertThat(discover(sibling)).isEqualTo(200);
    assertThat(bearerMe(owner.token())).isEqualTo(200);

    var done = lifecycle(ApiPaths.BROWSER_LOGOUT_ALL, session, session.csrf(), ORIGIN, proof);
    assertThat(done.getStatus()).isEqualTo(204);
    assertThat(done.getHeader("Cache-Control")).isEqualTo("no-store");
    assertThat(expires(done, BrowserCredentialParser.SESSION_COOKIE)).isTrue();
    assertThat(discover(session)).isEqualTo(401);
    assertThat(discover(sibling)).as("every browser session").isEqualTo(401);
    assertThat(bearerMe(owner.token())).as("every transport").isEqualTo(401);
    assertThat(discover(foreign)).as("other owners untouched").isEqualTo(200);
    assertThat(lifecycle(ApiPaths.BROWSER_LOGOUT_ALL, session, session.csrf(), ORIGIN, proof).getStatus())
      .as("no replay with a revoked session").isEqualTo(401);
    assertThat(loginStatus(owner.email(), PASSWORD)).as("the password is unchanged").isEqualTo(200);
  }

  /** #440 review: refusal precedence and shapes on both owner lifecycle routes; no password oracle without a session. */
  @Test
  void ownerLifecycleRoutesRefuseBeforeAnyPasswordWork() throws Exception {
    var owner = accounts.register(UUID.randomUUID() + "@example.invalid", PASSWORD);
    var session = signIn(owner.email(), PASSWORD);
    var dead = signIn(owner.email(), PASSWORD);
    assertThat(send(control(post(ApiPaths.BROWSER_LOGOUT)).header("Cookie", dead.cookie())
      .header(BrowserCsrfComponents.HEADER, dead.csrf()).content("{}")).getStatus()).isEqualTo(204);
    String next = "Synthetic replacement passphrase!43";
    java.util.Map<String, String[]> bodies = new java.util.LinkedHashMap<>();
    bodies.put(ApiPaths.BROWSER_LOGOUT_ALL,
      new String[]{JSON.createObjectNode().put("currentPassword", "wrong synthetic password").toString(),
        JSON.createObjectNode().put("currentPassword", PASSWORD).put("extra", 1).toString()});
    bodies.put(ApiPaths.BROWSER_PASSWORD,
      new String[]{
        JSON.createObjectNode().put("currentPassword", "wrong synthetic password").put("newPassword", next).toString(),
        JSON.createObjectNode().put("currentPassword", PASSWORD).put("newPassword", next).put("extra", 1).toString()});
    for (var route : bodies.entrySet()) {
      String path = route.getKey(), wrong = route.getValue()[0], extra = route.getValue()[1];
      // A signed-out or unknown session gets 401 even with a wrong password: no password oracle.
      assertThat(lifecycle(path, dead, dead.csrf(), ORIGIN, wrong).getStatus()).as(path + " dead").isEqualTo(401);
      assertThat(lifecycle(path, new Signed(BrowserCredentialParser.SESSION_COOKIE + "=" + "A".repeat(43), "x"), "x",
        ORIGIN, wrong).getStatus()).as(path + " unknown").isEqualTo(401);
      // CSRF and Origin refusals never look like a password failure.
      for (var refused : new MockHttpServletResponse[]{lifecycle(path, session, null, ORIGIN, wrong),
        lifecycle(path, session, session.csrf(), "https://attacker.example", wrong)}) {
        assertThat(refused.getStatus()).as(path).isEqualTo(403);
        assertThat(refused.getContentAsString()).as(path).doesNotContain("browser_password_incorrect");
      }
      // Fetch Metadata must describe a same-origin fetch.
      assertThat(send(post(path).header("X-Keynest-Browser", "1").header("Origin", ORIGIN)
        .header("Cookie", session.cookie()).header(BrowserCsrfComponents.HEADER, session.csrf())
        .header("Sec-Fetch-Site", "cross-site").contentType("application/json").content(wrong)).getStatus())
        .as(path + " cross-site").isEqualTo(403);
      // Bounded shapes: unknown fields 400, a form content type 415; a bearer alone is no browser credential.
      assertThat(lifecycle(path, session, session.csrf(), ORIGIN, extra).getStatus()).as(path + " extra")
        .isEqualTo(400);
      assertThat(send(post(path).header("X-Keynest-Browser", "1").header("Origin", ORIGIN)
        .header("Cookie", session.cookie()).header(BrowserCsrfComponents.HEADER, session.csrf())
        .contentType("application/x-www-form-urlencoded").content("currentPassword=x")).getStatus()).as(path + " form")
        .isEqualTo(415);
      assertThat(send(post(path).header("X-Keynest-Browser", "1").header("Origin", ORIGIN)
        .header("Authorization", "Bearer " + owner.token()).contentType("application/json").content(wrong)).getStatus())
        .as(path + " bearer alone").isEqualTo(400);
    }
    assertThat(discover(session)).isEqualTo(200);
    assertThat(loginStatus(owner.email(), PASSWORD)).as("nothing changed").isEqualTo(200);
  }

  /**
   * #441: over the real filters, an oversized body is 413 and a duplicated field is 400 on both owner lifecycle routes.
   * Neither reaches password work, neither is mistaken for a password failure, and CSRF is still checked first.
   */
  @Test
  void ownerLifecycleRoutesRefuseOversizedAndDuplicateBodiesWithoutChangingAnything() throws Exception {
    var owner = accounts.register(UUID.randomUUID() + "@example.invalid", PASSWORD);
    var session = signIn(owner.email(), PASSWORD);
    String next = "Synthetic replacement passphrase!43";
    String padding = "a".repeat(400 * 1024);
    java.util.Map<String, String[]> bodies = new java.util.LinkedHashMap<>();
    bodies.put(ApiPaths.BROWSER_LOGOUT_ALL, new String[]{"{\"currentPassword\":\"" + padding + "\"}",
      "{\"currentPassword\":\"" + PASSWORD + "\",\"currentPassword\":\"" + PASSWORD + "\"}"});
    bodies.put(ApiPaths.BROWSER_PASSWORD, new String[]{
      "{\"currentPassword\":\"" + PASSWORD + "\",\"newPassword\":\"" + padding + "\"}",
      "{\"currentPassword\":\"" + PASSWORD + "\",\"newPassword\":\"" + next + "\",\"newPassword\":\"" + next + "\"}"});
    for (var route : bodies.entrySet()) {
      String path = route.getKey(), oversized = route.getValue()[0], duplicate = route.getValue()[1];
      var large = lifecycle(path, session, session.csrf(), ORIGIN, oversized);
      assertThat(large.getStatus()).as(path + " oversized").isEqualTo(413);
      assertThat(large.getContentAsString()).as(path + " oversized")
        .isEqualTo("{\"error\":\"browser_request_refused\"}");
      assertThat(large.getHeader("Cache-Control")).as(path + " oversized").isEqualTo("no-store");
      assertThat(large.getHeaders("Set-Cookie")).as(path + " oversized").isEmpty();
      var twice = lifecycle(path, session, session.csrf(), ORIGIN, duplicate);
      assertThat(twice.getStatus()).as(path + " duplicate").isEqualTo(400);
      assertThat(twice.getContentAsString()).as(path + " duplicate")
        .isEqualTo("{\"error\":\"browser_request_refused\"}");
      assertThat(twice.getHeaders("Set-Cookie")).as(path + " duplicate").isEmpty();
      // The CSRF check comes before the body is read, whatever its size.
      var unchecked = lifecycle(path, session, null, ORIGIN, oversized);
      assertThat(unchecked.getStatus()).as(path + " oversized without CSRF").isEqualTo(403);
      assertThat(unchecked.getContentAsString()).doesNotContain("browser_password_incorrect");
    }
    assertThat(discover(session)).as("the session is still live").isEqualTo(200);
    assertThat(bearerMe(owner.token())).as("the bearer is still live").isEqualTo(200);
    assertThat(loginStatus(owner.email(), PASSWORD)).as("the password is unchanged").isEqualTo(200);
    assertThat(loginStatus(owner.email(), next)).as("no replacement happened").isEqualTo(401);
  }

  @Test
  void passwordChangeReplacesTheHashRevokesSessionsAndIssuesAFreshBrowserSession() throws Exception {
    var owner = accounts.register(UUID.randomUUID() + "@example.invalid", PASSWORD);
    var session = signIn(owner.email(), PASSWORD);
    var sibling = signIn(owner.email(), PASSWORD);
    var stranger = accounts.register(UUID.randomUUID() + "@example.invalid", PASSWORD);
    var foreign = signIn(stranger.email(), PASSWORD);
    String next = "Synthetic replacement passphrase!43";
    String change = JSON.createObjectNode().put("currentPassword", PASSWORD).put("newPassword", next).toString();

    for (String csrf : new String[]{null, sibling.csrf(), foreign.csrf(), "synthetic-not-a-presentation"})
      assertThat(lifecycle(ApiPaths.BROWSER_PASSWORD, session, csrf, ORIGIN, change).getStatus()).as("csrf=" + csrf)
        .isEqualTo(403);
    for (String origin : new String[]{null, "null", "https://attacker.example", "http://keynest.example"})
      assertThat(lifecycle(ApiPaths.BROWSER_PASSWORD, session, session.csrf(), origin, change).getStatus())
        .as("Origin " + origin).isEqualTo(403);
    var wrong = lifecycle(ApiPaths.BROWSER_PASSWORD, session, session.csrf(), ORIGIN,
      JSON.createObjectNode().put("currentPassword", "wrong synthetic password").put("newPassword", next).toString());
    assertThat(wrong.getStatus()).isEqualTo(403);
    assertThat(body(wrong).path("error").asText()).isEqualTo("browser_password_incorrect");
    assertThat(wrong.getHeaders("Set-Cookie")).isEmpty();
    for (String bad : new String[]{"{}", JSON.createObjectNode().put("currentPassword", PASSWORD).toString(),
      JSON.createObjectNode().put("currentPassword", PASSWORD).put("newPassword", "short").toString()})
      assertThat(lifecycle(ApiPaths.BROWSER_PASSWORD, session, session.csrf(), ORIGIN, bad).getStatus())
        .as(bad.replace(PASSWORD, "<current>")).isEqualTo(400);
    assertThat(discover(session)).isEqualTo(200);
    assertThat(discover(sibling)).isEqualTo(200);
    assertThat(bearerMe(owner.token())).isEqualTo(200);

    var replaced = lifecycle(ApiPaths.BROWSER_PASSWORD, session, session.csrf(), ORIGIN, change);
    assertThat(replaced.getStatus()).isEqualTo(200);
    assertThat(replaced.getHeader("Cache-Control")).isEqualTo("no-store");
    String text = replaced.getContentAsString();
    assertThat(text).doesNotContain(next, PASSWORD, "token");
    assertThat(body(replaced).path("authenticated").asBoolean()).isTrue();
    var fresh = new Signed(
      BrowserCredentialParser.SESSION_COOKIE + "=" + cookie(replaced, BrowserCredentialParser.SESSION_COOKIE, null),
      body(replaced).path("csrf").asText());
    assertThat(fresh.cookie()).isNotEqualTo(session.cookie());
    assertThat(fresh.csrf()).isNotEmpty().isNotEqualTo(session.csrf());
    assertThat(discover(fresh)).as("the fresh session works").isEqualTo(200);
    assertThat(discover(session)).as("the replaced session is revoked").isEqualTo(401);
    assertThat(discover(sibling)).as("other browser sessions are revoked").isEqualTo(401);
    assertThat(bearerMe(owner.token())).as("bearer sessions are revoked").isEqualTo(401);
    assertThat(discover(foreign)).as("other owners untouched").isEqualTo(200);
    // The old CSRF value does not carry over to the new session.
    assertThat(send(get(ApiPaths.BROWSER + "/session").header("Cookie", fresh.cookie())
      .header(BrowserCsrfComponents.HEADER, session.csrf())).getStatus()).isEqualTo(403);
    assertThat(loginStatus(owner.email(), PASSWORD)).as("old password").isEqualTo(401);
    assertThat(loginStatus(owner.email(), next)).as("new password").isEqualTo(200);
    assertThat(lifecycle(ApiPaths.BROWSER_PASSWORD, session, session.csrf(), ORIGIN, change).getStatus())
      .as("no replay with the replaced session").isEqualTo(401);
  }

  private int ownerSessions(UUID owner) {
    return new org.springframework.jdbc.core.JdbcTemplate(data)
      .queryForObject("SELECT COUNT(*) FROM auth_sessions WHERE user_id = ?", Integer.class, owner);
  }

  /**
   * #441: arms one failure in the next owner-locked mutation (password replacement or sign-out of every session), at
   * the fresh session check that runs inside its transaction. With {@code afterCommit} false the commit itself fails and
   * rolls back; with it true the failure comes once the commit has happened.
   */
  private void failNextOwnerTransaction(boolean afterCommit) {
    var armed = new java.util.concurrent.atomic.AtomicBoolean(true);
    org.mockito.Mockito.doAnswer(invocation -> {
      Object result = invocation.callRealMethod();
      if (armed.getAndSet(false))
        org.springframework.transaction.support.TransactionSynchronizationManager
          .registerSynchronization(new org.springframework.transaction.support.TransactionSynchronization() {
            @Override
            public void beforeCommit(boolean readOnly) {
              if (!afterCommit)
                throw new IllegalStateException("synthetic commit failure");
            }

            @Override
            public void afterCommit() {
              if (afterCommit)
                throw new IllegalStateException("synthetic failure after commit");
            }
          });
      return result;
    }).when(ownerProof).current(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
  }

  private static void uncertain(MockHttpServletResponse response) throws Exception {
    assertThat(response.getStatus()).isEqualTo(503);
    assertThat(response.getContentAsString()).isEqualTo("{\"error\":\"browser_unavailable\"}");
    assertThat(response.getContentAsString()).doesNotContain("synthetic", "commit");
    assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
    assertThat(response.getHeaders("Set-Cookie")).isEmpty();
  }

  /** #441: a password replacement whose commit fails answers the uncertain 503 and leaves every authority as it was. */
  @Test
  void passwordChangeWhoseCommitFailsRollsBackAndStaysUncertain() throws Exception {
    var owner = accounts.register(UUID.randomUUID() + "@example.invalid", PASSWORD);
    var session = signIn(owner.email(), PASSWORD);
    var sibling = signIn(owner.email(), PASSWORD);
    String next = "Synthetic replacement passphrase!43";
    int before = ownerSessions(owner.userId());
    failNextOwnerTransaction(false);

    uncertain(lifecycle(ApiPaths.BROWSER_PASSWORD, session, session.csrf(), ORIGIN,
      JSON.createObjectNode().put("currentPassword", PASSWORD).put("newPassword", next).toString()));
    assertThat(ownerSessions(owner.userId())).as("no session added or removed").isEqualTo(before);
    assertThat(discover(session)).as("the acting session is still live").isEqualTo(200);
    assertThat(discover(sibling)).as("the sibling session is still live").isEqualTo(200);
    assertThat(bearerMe(owner.token())).as("the bearer is still live").isEqualTo(200);
    assertThat(loginStatus(owner.email(), PASSWORD)).as("the old password still works").isEqualTo(200);
    assertThat(loginStatus(owner.email(), next)).as("the new password was not stored").isEqualTo(401);
  }

  /**
   * #441: a password replacement that committed before the failure still answers the uncertain 503 and sets no cookie.
   * Discovery then finds the old session revoked, and the owner signs in again with the new password.
   */
  @Test
  void passwordChangeThatFailsAfterItsCommitIsRecoveredByDiscovery() throws Exception {
    var owner = accounts.register(UUID.randomUUID() + "@example.invalid", PASSWORD);
    var session = signIn(owner.email(), PASSWORD);
    var sibling = signIn(owner.email(), PASSWORD);
    String next = "Synthetic replacement passphrase!43";
    failNextOwnerTransaction(true);

    uncertain(lifecycle(ApiPaths.BROWSER_PASSWORD, session, session.csrf(), ORIGIN,
      JSON.createObjectNode().put("currentPassword", PASSWORD).put("newPassword", next).toString()));
    assertThat(discover(session)).as("discovery finds the replaced session revoked").isEqualTo(401);
    assertThat(discover(sibling)).as("the sibling session is revoked").isEqualTo(401);
    assertThat(bearerMe(owner.token())).as("the bearer is revoked").isEqualTo(401);
    assertThat(loginStatus(owner.email(), PASSWORD)).as("the old password is refused").isEqualTo(401);
    assertThat(loginStatus(owner.email(), next)).as("the new password works").isEqualTo(200);
  }

  /** #441: sign-out of every device whose commit fails answers the uncertain 503 and revokes nothing. */
  @Test
  void logoutAllWhoseCommitFailsRollsBackAndStaysUncertain() throws Exception {
    var owner = accounts.register(UUID.randomUUID() + "@example.invalid", PASSWORD);
    var session = signIn(owner.email(), PASSWORD);
    var sibling = signIn(owner.email(), PASSWORD);
    int before = ownerSessions(owner.userId());
    failNextOwnerTransaction(false);

    uncertain(lifecycle(ApiPaths.BROWSER_LOGOUT_ALL, session, session.csrf(), ORIGIN,
      JSON.createObjectNode().put("currentPassword", PASSWORD).toString()));
    assertThat(ownerSessions(owner.userId())).as("no session removed").isEqualTo(before);
    assertThat(discover(session)).as("the acting session is still live").isEqualTo(200);
    assertThat(discover(sibling)).as("the sibling session is still live").isEqualTo(200);
    assertThat(bearerMe(owner.token())).as("the bearer is still live").isEqualTo(200);
  }

  /**
   * #441: sign-out of every device that committed before the failure answers the uncertain 503 without expiring the
   * cookie. Discovery finds every session revoked, and the next bootstrap expires the dead cookie.
   */
  @Test
  void logoutAllThatFailsAfterItsCommitIsRecoveredByDiscovery() throws Exception {
    var owner = accounts.register(UUID.randomUUID() + "@example.invalid", PASSWORD);
    var session = signIn(owner.email(), PASSWORD);
    var sibling = signIn(owner.email(), PASSWORD);
    failNextOwnerTransaction(true);

    uncertain(lifecycle(ApiPaths.BROWSER_LOGOUT_ALL, session, session.csrf(), ORIGIN,
      JSON.createObjectNode().put("currentPassword", PASSWORD).toString()));
    assertThat(ownerSessions(owner.userId())).as("every session removed").isZero();
    assertThat(discover(session)).as("discovery finds the session revoked").isEqualTo(401);
    assertThat(discover(sibling)).isEqualTo(401);
    assertThat(bearerMe(owner.token())).isEqualTo(401);
    var boot = send(control(post(ApiPaths.BROWSER_BOOTSTRAP)).header("Cookie", session.cookie()).content("{}"));
    assertThat(boot.getStatus()).isEqualTo(401);
    assertThat(expires(boot, BrowserCredentialParser.SESSION_COOKIE)).as("the dead cookie is expired").isTrue();
    assertThat(loginStatus(owner.email(), PASSWORD)).as("the password is unchanged").isEqualTo(200);
  }

  @Test
  void signInDiscoveryAndSignOutWithExactCookiesAndCsrfOnEveryUse(
    org.springframework.boot.test.system.CapturedOutput output) throws Exception {
    var owner = accounts.register(UUID.randomUUID() + "@example.invalid", PASSWORD);

    var boot = send(control(post(ApiPaths.BROWSER_BOOTSTRAP)).content("{}"));
    assertThat(boot.getStatus()).isEqualTo(200);
    String bootstrap = cookie(boot, BrowserCredentialParser.BOOTSTRAP_COOKIE, "300");
    assertThat(bootstrap).hasSize(43);
    assertThat(body(boot).path("authenticated").asBoolean(true)).isFalse();
    String bootCsrf = body(boot).path("csrf").asText();
    assertThat(bootCsrf).isNotEmpty();
    secretFree(boot, bootstrap);

    // Reuse: a fresh masked presentation of the same bootstrap, no new cookie or state.
    var reuse = send(control(post(ApiPaths.BROWSER_BOOTSTRAP)).content("{}").header("Cookie",
      BrowserCredentialParser.BOOTSTRAP_COOKIE + "=" + bootstrap));
    assertThat(reuse.getStatus()).isEqualTo(200);
    assertThat(reuse.getHeaders("Set-Cookie")).isEmpty();
    assertThat(body(reuse).path("csrf").asText()).isNotEmpty();

    String loginBody = JSON.createObjectNode().put("email", owner.email()).put("password", PASSWORD).toString();
    String bootCookie = BrowserCredentialParser.BOOTSTRAP_COOKIE + "=" + bootstrap;
    assertThat(send(control(post(ApiPaths.BROWSER_LOGIN)).header("Cookie", bootCookie).content(loginBody)).getStatus())
      .as("login without CSRF").isEqualTo(403);
    var wrong = send(control(post(ApiPaths.BROWSER_LOGIN)).header("Cookie", bootCookie)
      .header(BrowserCsrfComponents.HEADER, bootCsrf).content(JSON.createObjectNode().put("email", owner.email())
        .put("password", "wrong synthetic password value").toString()));
    assertThat(wrong.getStatus()).isEqualTo(401);
    assertThat(wrong.getHeaders("Set-Cookie")).isEmpty();

    var login = send(control(post(ApiPaths.BROWSER_LOGIN)).header("Cookie", bootCookie)
      .header(BrowserCsrfComponents.HEADER, bootCsrf).content(loginBody));
    assertThat(login.getStatus()).isEqualTo(200);
    String session = cookie(login, BrowserCredentialParser.SESSION_COOKIE, null);
    assertThat(session).hasSize(43).isNotEqualTo(bootstrap);
    assertThat(expires(login, BrowserCredentialParser.BOOTSTRAP_COOKIE)).isTrue();
    var identity = body(login);
    assertThat(identity.path("authenticated").asBoolean()).isTrue();
    assertThat(identity.path("email").asText()).isEqualTo(owner.email());
    assertThat(identity.has("token")).isFalse();
    String csrf = identity.path("csrf").asText();
    secretFree(login, session, bootstrap, PASSWORD);

    // The consumed bootstrap cannot sign in again.
    assertThat(send(control(post(ApiPaths.BROWSER_LOGIN)).header("Cookie", bootCookie)
      .header(BrowserCsrfComponents.HEADER, bootCsrf).content(loginBody)).getStatus()).isIn(401, 403);

    String sessionCookie = BrowserCredentialParser.SESSION_COOKIE + "=" + session;
    assertThat(send(get(ApiPaths.BROWSER + "/session").header("Cookie", sessionCookie)).getStatus())
      .as("discovery without CSRF").isEqualTo(403);
    assertThat(send(
      get(ApiPaths.BROWSER + "/session").header("Cookie", sessionCookie).header(BrowserCsrfComponents.HEADER, bootCsrf))
      .getStatus()).as("old bootstrap CSRF").isEqualTo(403);
    var discovered = send(
      get(ApiPaths.BROWSER + "/session").header("Cookie", sessionCookie).header(BrowserCsrfComponents.HEADER, csrf));
    assertThat(discovered.getStatus()).isEqualTo(200);
    assertThat(body(discovered).path("userId").asText()).isEqualTo(owner.userId().toString());
    assertThat(body(discovered).has("csrf")).isFalse();
    secretFree(discovered, session);

    // Discovery through bootstrap returns the session identity and a presentation, without a new session.
    var rediscovered = send(control(post(ApiPaths.BROWSER_BOOTSTRAP)).content("{}").header("Cookie", sessionCookie));
    assertThat(rediscovered.getStatus()).isEqualTo(200);
    assertThat(rediscovered.getHeaders("Set-Cookie")).isEmpty();
    assertThat(body(rediscovered).path("authenticated").asBoolean()).isTrue();

    // A live session cannot sign in again; account switching starts with sign-out.
    assertThat(send(control(post(ApiPaths.BROWSER_LOGIN)).header("Cookie", sessionCookie)
      .header(BrowserCsrfComponents.HEADER, csrf).content(loginBody)).getStatus()).isEqualTo(409);

    // A browser session grants no bearer authority.
    assertThat(send(post(ApiPaths.AUTH + "/me").header("Cookie", sessionCookie)).getStatus()).isIn(400, 401);

    assertThat(send(control(post(ApiPaths.BROWSER_LOGOUT)).header("Cookie", sessionCookie).content("{}")).getStatus())
      .as("logout without CSRF").isEqualTo(403);
    var logout = send(control(post(ApiPaths.BROWSER_LOGOUT)).header("Cookie", sessionCookie)
      .header(BrowserCsrfComponents.HEADER, csrf).content("{}"));
    assertThat(logout.getStatus()).isEqualTo(204);
    assertThat(expires(logout, BrowserCredentialParser.SESSION_COOKIE)).isTrue();
    assertThat(expires(logout, BrowserCredentialParser.BOOTSTRAP_COOKIE)).isTrue();
    assertThat(output.getAll()).contains("action=BROWSER_BOOTSTRAP outcome=SUCCESS http_status=200")
      .contains("action=BROWSER_LOGIN outcome=SUCCESS http_status=200")
      .contains("action=BROWSER_LOGIN outcome=REJECTED http_status=403")
      .contains("action=BROWSER_LOGOUT outcome=SUCCESS http_status=204");

    assertThat(send(
      get(ApiPaths.BROWSER + "/session").header("Cookie", sessionCookie).header(BrowserCsrfComponents.HEADER, csrf))
      .getStatus()).isEqualTo(401);
    assertThat(send(control(post(ApiPaths.BROWSER_LOGOUT)).header("Cookie", sessionCookie)
      .header(BrowserCsrfComponents.HEADER, csrf).content("{}")).getStatus()).isEqualTo(401);
    // A stale session cookie at bootstrap is refused and its tuple expired, never promoted.
    var stale = send(control(post(ApiPaths.BROWSER_BOOTSTRAP)).content("{}").header("Cookie", sessionCookie));
    assertThat(stale.getStatus()).isEqualTo(401);
    // Manager Web tells a lifecycle refusal from "browser sessions off" by this browser_ code (D20).
    assertThat(stale.getContentAsString()).isEqualTo("{\"error\":\"browser_session_required\"}");
    assertThat(expires(stale, BrowserCredentialParser.SESSION_COOKIE)).isTrue();
  }

  @Test
  void clearExpiresBothCookiesRevokesABootstrapAndNeverAllocatesOrSignsOut() throws Exception {
    // Without any cookie: both exact tuples are expired and no state is created.
    int before = bootstraps();
    var empty = send(control(post(ApiPaths.BROWSER_CLEAR)).content("{}"));
    assertThat(empty.getStatus()).isEqualTo(204);
    assertThat(empty.getContentAsString()).isEmpty();
    assertThat(empty.getHeader("Cache-Control")).isEqualTo("no-store");
    assertThat(expires(empty, BrowserCredentialParser.SESSION_COOKIE)).isTrue();
    assertThat(expires(empty, BrowserCredentialParser.BOOTSTRAP_COOKIE)).isTrue();
    assertThat(bootstraps()).isEqualTo(before);

    // A presented bootstrap is revoked server-side, not just expired in the browser.
    var boot = send(control(post(ApiPaths.BROWSER_BOOTSTRAP)).content("{}"));
    String bootCookie = BrowserCredentialParser.BOOTSTRAP_COOKIE + "="
      + cookie(boot, BrowserCredentialParser.BOOTSTRAP_COOKIE, "300");
    String bootCsrf = body(boot).path("csrf").asText();
    int withBootstrap = bootstraps();
    var cleared = send(control(post(ApiPaths.BROWSER_CLEAR)).header("Cookie", bootCookie).content("{}"));
    assertThat(cleared.getStatus()).isEqualTo(204);
    assertThat(expires(cleared, BrowserCredentialParser.BOOTSTRAP_COOKIE)).isTrue();
    assertThat(bootstraps()).isEqualTo(withBootstrap - 1);
    var owner = accounts.register(UUID.randomUUID() + "@example.invalid", PASSWORD);
    assertThat(send(
      control(post(ApiPaths.BROWSER_LOGIN)).header("Cookie", bootCookie).header(BrowserCsrfComponents.HEADER, bootCsrf)
        .content(JSON.createObjectNode().put("email", owner.email()).put("password", PASSWORD).toString()))
      .getStatus()).as("a revoked bootstrap cannot sign in").isIn(401, 403);

    // A live session is refused with 409 and keeps working; it must use CSRF-protected logout.
    var session = signIn(owner.email(), PASSWORD);
    var live = send(control(post(ApiPaths.BROWSER_CLEAR)).header("Cookie", session.cookie()).content("{}"));
    assertThat(live.getStatus()).isEqualTo(409);
    assertThat(live.getContentAsString()).isEqualTo("{\"error\":\"browser_session_active\"}");
    assertThat(live.getHeaders("Set-Cookie")).isEmpty();
    assertThat(discover(session)).isEqualTo(200);

    // After sign-out the dead session cookie is simply expired.
    assertThat(send(control(post(ApiPaths.BROWSER_LOGOUT)).header("Cookie", session.cookie())
      .header(BrowserCsrfComponents.HEADER, session.csrf()).content("{}")).getStatus()).isEqualTo(204);
    var dead = send(control(post(ApiPaths.BROWSER_CLEAR)).header("Cookie", session.cookie()).content("{}"));
    assertThat(dead.getStatus()).isEqualTo(204);
    assertThat(expires(dead, BrowserCredentialParser.SESSION_COOKIE)).isTrue();
  }

  @Test
  void theClearOnlyRollbackModeIsAbsentWhileIssuanceIsEnabled() {
    assertThat(context.getBeansOfType(BrowserClearOnlyConfiguration.class)).isEmpty();
    assertThat(context.getBeansOfType(BrowserSessionConfiguration.class)).hasSize(1);
  }

  @Test
  void clearAdmitsOnlyTheExactBrowserRequest() throws Exception {
    String[][] refused = {{"no Origin", "403"}, {"foreign Origin", "403"}, {"no browser header", "403"},
      {"text body type", "415"}, {"non-empty body", "400"}, {"bearer", "400"}, {"query", "400"},
      {"cross-site fetch", "403"}};
    for (String[] attempt : refused) {
      var request = post(ApiPaths.BROWSER_CLEAR + (attempt[0].equals("query") ? "?x=1" : ""));
      if (!attempt[0].equals("no Origin"))
        request.header("Origin", attempt[0].equals("foreign Origin") ? "https://other.example" : ORIGIN);
      if (!attempt[0].equals("no browser header"))
        request.header("X-Keynest-Browser", "1");
      request.contentType(attempt[0].equals("text body type") ? "text/plain" : "application/json")
        .content(attempt[0].equals("non-empty body") ? "{\"all\":true}" : "{}");
      if (attempt[0].equals("bearer"))
        request.header("Authorization", "Bearer synthetic");
      if (attempt[0].equals("cross-site fetch"))
        request.header("Sec-Fetch-Site", "cross-site");
      var response = send(request);
      assertThat(response.getStatus()).as(attempt[0]).isEqualTo(Integer.parseInt(attempt[1]));
      assertThat(response.getHeaders("Set-Cookie")).as(attempt[0]).isEmpty();
    }
    assertThat(send(get(ApiPaths.BROWSER_CLEAR).header("Origin", ORIGIN).header("X-Keynest-Browser", "1")).getStatus())
      .isEqualTo(405);
  }

  @Test
  void admissionChecksOriginEvenWhenCorsTreatsTheRequestAsSameOrigin() throws Exception {
    // Served as https://other.example with a matching Origin: CORS sees same-origin, admission must still refuse.
    var response = send(post(ApiPaths.BROWSER_BOOTSTRAP).header("Origin", "https://other.example")
      .header("X-Keynest-Browser", "1").contentType("application/json").content("{}"), "other.example", "127.0.0.1");
    assertThat(response.getStatus()).isEqualTo(403);
    assertThat(response.getContentAsString()).isEqualTo("{\"error\":\"browser_request_forbidden\"}");
    assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
    assertThat(response.getHeaders("Set-Cookie")).isEmpty();
  }

  @Test
  void corsGivesBrowserRoutesNoGrantForOtherOrigins() throws Exception {
    var preflight = send(
      org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options(ApiPaths.BROWSER_LOGIN)
        .header("Origin", "http://localhost:4200").header("Access-Control-Request-Method", "POST"));
    assertThat(preflight.getStatus()).isEqualTo(403);
    assertThat(preflight.getHeader("Access-Control-Allow-Origin")).isNull();
  }

  @Test
  void admissionRefusesBeforeAnyStateOrWork() throws Exception {
    assertThat(
      send(post(ApiPaths.BROWSER_BOOTSTRAP).header("Origin", ORIGIN).contentType("application/json").content("{}"))
        .getStatus())
      .as("missing browser marker").isEqualTo(403);
    for (String origin : List.of("https://evil.example", "null", "https://keynest.example.evil",
      "http://keynest.example"))
      assertThat(send(post(ApiPaths.BROWSER_BOOTSTRAP).header("Origin", origin).header("X-Keynest-Browser", "1")
        .contentType("application/json").content("{}")).getStatus()).as(origin).isEqualTo(403);
    assertThat(send(
      post(ApiPaths.BROWSER_BOOTSTRAP).header("X-Keynest-Browser", "1").contentType("application/json").content("{}"))
      .getStatus()).as("missing Origin").isEqualTo(403);
    assertThat(
      send(control(post(ApiPaths.BROWSER_BOOTSTRAP)).header("Sec-Fetch-Site", "cross-site").content("{}")).getStatus())
      .isEqualTo(403);
    assertThat(send(control(post(ApiPaths.BROWSER_BOOTSTRAP)).header("Authorization", "Bearer synthetic").content("{}"))
      .getStatus()).as("bearer on a browser route").isEqualTo(400);
    var extra = send(control(post(ApiPaths.BROWSER_BOOTSTRAP)).content("{\"extra\":1}"));
    assertThat(extra.getStatus()).isEqualTo(400);
    assertThat(extra.getHeader("Cache-Control")).isEqualTo("no-store");
    assertThat(extra.getContentAsString()).isEqualTo("{\"error\":\"browser_request_refused\"}");
    assertThat(send(control(post(ApiPaths.BROWSER_BOOTSTRAP + "?x=1")).content("{}")).getStatus()).isEqualTo(400);
    assertThat(send(control(post(ApiPaths.BROWSER + "/logout-all"))
      .header("Cookie", BrowserCredentialParser.SESSION_COOKIE + "=" + "A".repeat(43)).content("{}")).getStatus())
      .as("slice 8c: an unknown session is refused before any password work").isEqualTo(401);
    assertThat(send(control(post(ApiPaths.BROWSER + "/unknown")).content("{}")).getStatus()).isEqualTo(404);
    assertThat(send(get(ApiPaths.BROWSER_BOOTSTRAP).header("Origin", ORIGIN)).getStatus()).isEqualTo(405);
    var duplicate = send(
      control(post(ApiPaths.BROWSER_BOOTSTRAP)).content("{}").header("Cookie", BrowserCredentialParser.BOOTSTRAP_COOKIE
        + "=" + "A".repeat(43) + "; " + BrowserCredentialParser.BOOTSTRAP_COOKIE + "=" + "B".repeat(43)));
    assertThat(duplicate.getStatus()).isEqualTo(400);
    assertThat(duplicate.getHeaders("Set-Cookie")).isEmpty();
  }

  /** ADR-0033 §1: with browser sessions on, a page can neither ask for a bearer nor use one. */
  @Test
  void bearerIsRefusedToABrowserPage() throws Exception {
    var owner = accounts.register(UUID.randomUUID() + "@example.invalid", PASSWORD);
    String credentials = JSON.createObjectNode().put("email", owner.email()).put("password", PASSWORD).toString();
    for (var page : List.<java.util.function.UnaryOperator<MockHttpServletRequestBuilder>>of(
      request -> request.header("Origin", ORIGIN), request -> request.header("sec-fetch-site", "same-origin"))) {
      var login = send(page.apply(post(ApiPaths.AUTH_LOGIN).contentType("application/json").content(credentials)));
      assertThat(login.getStatus()).as("bearer sign-in from a page").isEqualTo(403);
      assertThat(login.getContentAsString()).isEqualTo("{\"error\":\"bearer_from_browser\"}");
      assertThat(login.getHeader("Cache-Control")).isEqualTo("no-store");
      assertThat(send(page.apply(post(ApiPaths.AUTH_LOGIN_SECOND_FACTOR).contentType("application/json")
        .content("{\"challenge\":\"x\",\"code\":\"123456\"}"))).getStatus()).as("code step from a page").isEqualTo(403);
      assertThat(
        send(page.apply(get(ApiPaths.VAULT_ITEMS).header("Authorization", "Bearer " + owner.token()))).getStatus())
        .as("bearer use from a page").isEqualTo(403);
      assertThat(
        send(page.apply(post(ApiPaths.AUTH_ME).header("Authorization", "Bearer " + owner.token()))).getStatus())
        .isEqualTo(403);
    }
    assertThat(send(post(ApiPaths.AUTH_LOGIN).header("Origin", "https://evil.example").contentType("application/json")
      .content(credentials)).getStatus()).as("another site's page").isEqualTo(403);
    // Scripts and other non-browser clients send neither header and keep the bearer.
    assertThat(send(post(ApiPaths.AUTH_LOGIN).contentType("application/json").content(credentials)).getStatus())
      .isEqualTo(200);
    assertThat(send(get(ApiPaths.VAULT_ITEMS).header("Authorization", "Bearer " + owner.token())).getStatus())
      .isEqualTo(200);
    // Node's built-in fetch sends Sec-Fetch-Mode but neither Origin nor Sec-Fetch-Site: still a script.
    assertThat(send(post(ApiPaths.AUTH_LOGIN).header("Sec-Fetch-Mode", "cors").header("Sec-Fetch-Dest", "empty")
      .contentType("application/json").content(credentials)).getStatus()).as("Node fetch").isEqualTo(200);
    // Anonymous account routes a cookie page uses stay open to it.
    assertThat(send(post(ApiPaths.REGISTRATION_REQUEST).header("Origin", ORIGIN).contentType("application/json")
      .content("{\"email\":\"someone@example.invalid\"}")).getContentAsString()).doesNotContain("bearer_from_browser");
    var activation = send(post(ApiPaths.REGISTRATION_ACTIVATE).header("Origin", ORIGIN)
      .header("sec-fetch-site", "same-origin").contentType("application/json")
      .content("{\"token\":\"" + "A".repeat(43) + "\",\"newPassword\":\"" + PASSWORD + "\"}"));
    assertThat(activation.getStatus()).as("an unknown activation link, without a cookie").isEqualTo(400);
    assertThat(activation.getContentAsString()).contains("VERIFICATION_LINK_INVALID");
  }

  private java.time.Instant browserExpiry(UUID owner) {
    return new org.springframework.jdbc.core.JdbcTemplate(data)
      .queryForObject("SELECT expires_at FROM auth_sessions WHERE user_id = ? AND transport_kind = 'BROWSER_COOKIE'",
        java.time.OffsetDateTime.class, owner)
      .toInstant();
  }

  private void setBrowserTimes(UUID owner, java.time.Instant created, java.time.Instant expires) {
    new org.springframework.jdbc.core.JdbcTemplate(data).update(
      "UPDATE auth_sessions SET created_at = ?, expires_at = ? WHERE user_id = ? AND transport_kind = 'BROWSER_COOKIE'",
      java.time.OffsetDateTime.ofInstant(created, java.time.ZoneOffset.UTC),
      java.time.OffsetDateTime.ofInstant(expires, java.time.ZoneOffset.UTC), owner);
  }

  /** An active session's CSRF value must last as long as the session, or its requests are refused 30 minutes in. */
  @Test
  void anOwnerRequestMovesTheCsrfExpiryWithTheSession() throws Exception {
    var owner = accounts.register(UUID.randomUUID() + "@example.invalid", PASSWORD);
    var session = signIn(owner.email(), PASSWORD);
    var jdbc = new org.springframework.jdbc.core.JdbcTemplate(data);
    // 29 minutes after sign-in: the session and its CSRF value both have one minute left.
    for (String table : new String[]{"auth_sessions", "browser_csrf_sessions"}) {
      String key = table.equals("auth_sessions") ? "token_digest" : "session_digest";
      assertThat(jdbc.update(
        "UPDATE " + table + " SET created_at = ?, expires_at = ? WHERE " + key
          + " IN (SELECT token_digest FROM auth_sessions WHERE user_id = ? AND transport_kind = 'BROWSER_COOKIE')",
        java.time.OffsetDateTime.now().minusMinutes(29), java.time.OffsetDateTime.now().plusMinutes(1), owner.userId()))
        .isEqualTo(1);
    }
    assertThat(send(
      get(ApiPaths.VAULT_ITEMS).header("Cookie", session.cookie()).header(BrowserCsrfComponents.HEADER, session.csrf()))
      .getStatus()).isEqualTo(200);
    var csrfExpiry = jdbc.queryForObject("SELECT c.expires_at FROM browser_csrf_sessions c JOIN auth_sessions s "
      + "ON s.token_digest = c.session_digest WHERE s.user_id = ?", java.time.OffsetDateTime.class, owner.userId());
    assertThat(csrfExpiry.toInstant()).as("moves with the session").isEqualTo(browserExpiry(owner.userId()))
      .isAfter(java.time.Instant.now().plusSeconds(28 * 60));
  }

  /** ADR-0033 §2: 30 minutes without an owner request ends a browser session, and 12 hours in all. */
  @Test
  void browserSessionsEndWhenIdleAndAfterTheirLifetime() throws Exception {
    var owner = accounts.register(UUID.randomUUID() + "@example.invalid", PASSWORD);
    var now = java.time.Instant.now();
    var session = signIn(owner.email(), PASSWORD);
    assertThat(browserExpiry(owner.userId())).as("starts with the idle limit").isBetween(now.plusSeconds(29 * 60),
      now.plusSeconds(31 * 60));
    assertThat(send(get(ApiPaths.BROWSER + "/session").header("Cookie", session.cookie())
      .header(BrowserCsrfComponents.HEADER, session.csrf())).getStatus()).isEqualTo(200);

    // An owner request moves the expiry to 30 minutes from now; discovery does not.
    setBrowserTimes(owner.userId(), now.minusSeconds(3600), now.plusSeconds(300));
    assertThat(discover(session)).isEqualTo(200);
    assertThat(browserExpiry(owner.userId())).as("discovery keeps the expiry").isBetween(now.plusSeconds(299),
      now.plusSeconds(301));
    assertThat(send(
      get(ApiPaths.VAULT_ITEMS).header("Cookie", session.cookie()).header(BrowserCsrfComponents.HEADER, session.csrf()))
      .getStatus()).isEqualTo(200);
    assertThat(browserExpiry(owner.userId())).as("an owner request extends it").isBetween(now.plusSeconds(29 * 60),
      now.plusSeconds(31 * 60));

    // Never past 12 hours from creation.
    setBrowserTimes(owner.userId(), now.minusSeconds(12 * 3600 - 600), now.plusSeconds(60));
    assertThat(send(
      get(ApiPaths.VAULT_ITEMS).header("Cookie", session.cookie()).header(BrowserCsrfComponents.HEADER, session.csrf()))
      .getStatus()).isEqualTo(200);
    assertThat(browserExpiry(owner.userId())).as("capped by the lifetime").isBetween(now.plusSeconds(590),
      now.plusSeconds(610));

    // A session with a longer expiry than the limits allow (issued before them) comes down at its next use.
    setBrowserTimes(owner.userId(), now.minusSeconds(3600), now.plusSeconds(6 * 86400));
    assertThat(send(
      get(ApiPaths.VAULT_ITEMS).header("Cookie", session.cookie()).header(BrowserCsrfComponents.HEADER, session.csrf()))
      .getStatus()).isEqualTo(200);
    assertThat(browserExpiry(owner.userId())).as("lowered to the idle limit").isBetween(now.plusSeconds(29 * 60),
      now.plusSeconds(31 * 60));
    setBrowserTimes(owner.userId(), now.minusSeconds(13 * 3600), now.plusSeconds(6 * 86400));
    assertThat(send(
      get(ApiPaths.VAULT_ITEMS).header("Cookie", session.cookie()).header(BrowserCsrfComponents.HEADER, session.csrf()))
      .getStatus()).as("past its 12 hours").isEqualTo(401);
    assertThat(browserExpiry(owner.userId())).isBefore(java.time.Instant.now());

    // Idle past the limit: refused everywhere, and an owner request does not bring it back.
    setBrowserTimes(owner.userId(), now.minusSeconds(3600), now.minusSeconds(1));
    assertThat(send(
      get(ApiPaths.VAULT_ITEMS).header("Cookie", session.cookie()).header(BrowserCsrfComponents.HEADER, session.csrf()))
      .getStatus()).isEqualTo(401);
    assertThat(discover(session)).isEqualTo(401);
    assertThat(browserExpiry(owner.userId())).isBefore(java.time.Instant.now());
    assertThat(send(get(ApiPaths.VAULT_ITEMS).header("Authorization", "Bearer " + owner.token())).getStatus())
      .as("bearer sessions keep their own seven days").isEqualTo(200);
  }

  /**
   * ADR-0039 §1: an impact preview counts as one reveal for a browser session, a refused draft counts nothing, bearer
   * previews are not counted, and both new routes need the CSRF check like the other cookie routes.
   */
  @Test
  void browserImpactPreviewsCountTowardTheRevealBudget() throws Exception {
    var owner = accounts.register(UUID.randomUUID() + "@example.invalid", PASSWORD);
    String bearer = "Bearer " + owner.token();
    var session = signIn(owner.email(), PASSWORD);
    String preview = ApiPaths.ACCOUNT_PASSWORD_POLICY_PREVIEW;
    String draft = "{\"mode\":\"default\"}";
    for (String csrf : new String[]{null, "synthetic-not-a-presentation"})
      assertThat(read(() -> json(post(preview), draft), session, csrf).getStatus()).as("preview csrf=" + csrf)
        .isEqualTo(403);
    assertThat(read(() -> json(post(ApiPaths.AI_RULES_SUGGEST), "{\"providerId\":\"x\",\"text\":\"y\"}"), session, null)
      .getStatus()).as("suggest without CSRF").isEqualTo(403);
    // ADR-0045: the three breach routes too.
    for (var route : java.util.Map.of(ApiPaths.AI_BREACH_CLEAN, "{\"text\":\"y\"}", ApiPaths.AI_BREACH_READ,
      "{\"providerId\":\"x\",\"text\":\"y\"}", ApiPaths.VAULT_BREACH_CHECK, "{\"companies\":[\"y\"]}").entrySet())
      assertThat(read(() -> json(post(route.getKey()), route.getValue()), session, null).getStatus())
        .as(route.getKey() + " without CSRF").isEqualTo(403);
    // ADR-0046: reading a website's error, and correcting an item's own rules.
    assertThat(
      read(() -> json(post(ApiPaths.AI_RULES_READ_ERROR), "{\"providerId\":\"x\",\"text\":\"y\"}"), session, null)
        .getStatus())
      .as("read error without CSRF").isEqualTo(403);
    String correction = "{\"stated\":{\"maxLength\":12}}";
    assertThat(read(() -> json(post(ApiPaths.VAULT_ITEM_RULES_CORRECT), correction), session, null).getStatus())
      .as("correction without CSRF").isEqualTo(403);
    assertThat(
      read(() -> json(post(ApiPaths.VAULT_ITEM_RULES_CORRECT), correction), session, session.csrf()).getStatus())
      .as("correction with CSRF").isEqualTo(200);
    assertThat(read(() -> json(post(ApiPaths.VAULT_BREACH_CHECK), "{\"companies\":[\"y\"]}"), session, session.csrf())
      .getStatus()).as("breach check with CSRF").isEqualTo(200);
    for (int i = 0; i < 3; i++)
      assertThat(read(() -> json(post(preview), "{}"), session, session.csrf()).getStatus()).as("refused draft")
        .isEqualTo(400);
    for (int i = 0; i < 10; i++)
      assertThat(read(() -> json(post(preview), draft), session, session.csrf()).getStatus()).as("preview " + (i + 1))
        .isEqualTo(200);
    var refused = read(() -> json(post(preview), draft), session, session.csrf());
    assertThat(refused.getStatus()).isEqualTo(403);
    assertThat(refused.getContentAsString()).isEqualTo("{\"error\":\"reveal_unlock_required\"}");
    assertThat(send(json(post(preview), draft).header("Authorization", bearer)).getStatus())
      .as("bearer clients are not counted").isEqualTo(200);
  }

  /** ADR-0033 §2: ten reveals in five minutes per browser session, then the account password again. */
  @Test
  void browserRevealsNeedThePasswordAgainAfterTheBudget() throws Exception {
    var owner = accounts.register(UUID.randomUUID() + "@example.invalid", PASSWORD);
    String bearer = "Bearer " + owner.token();
    var created = send(post(ApiPaths.VAULT_ITEMS).header("Authorization", bearer).contentType("application/json")
      .content("{\"label\":\"Budget target\",\"username\":\"owner@example.invalid\",\"generate\":true}"));
    assertThat(created.getStatus()).isEqualTo(200);
    String reveal = ApiPaths.VAULT_ITEMS + "/" + body(created).path("id").asText() + "/reveal";
    var session = signIn(owner.email(), PASSWORD);
    var other = signIn(owner.email(), PASSWORD);
    for (int i = 0; i < 10; i++)
      assertThat(read(() -> post(reveal), session, session.csrf()).getStatus()).as("reveal " + (i + 1)).isEqualTo(200);
    var refused = read(() -> post(reveal), session, session.csrf());
    assertThat(refused.getStatus()).isEqualTo(403);
    assertThat(refused.getContentAsString()).isEqualTo("{\"error\":\"reveal_unlock_required\"}");
    assertThat(refused.getHeader("Cache-Control")).isEqualTo("no-store");
    assertThat(read(() -> post(reveal), other, other.csrf()).getStatus()).as("another session has its own count")
      .isEqualTo(200);
    assertThat(send(post(reveal).header("Authorization", bearer)).getStatus()).as("bearer clients are not counted")
      .isEqualTo(200);

    String unlock = ApiPaths.BROWSER + "/unlock";
    assertThat(
      send(control(post(unlock)).header("Cookie", session.cookie()).content("{\"currentPassword\":\"x\"}")).getStatus())
      .as("no CSRF").isEqualTo(403);
    var wrong = send(control(post(unlock)).header("Cookie", session.cookie())
      .header(BrowserCsrfComponents.HEADER, session.csrf()).content("{\"currentPassword\":\"wrong synthetic\"}"));
    assertThat(wrong.getStatus()).isEqualTo(403);
    assertThat(wrong.getContentAsString()).isEqualTo("{\"error\":\"browser_password_incorrect\"}");
    assertThat(read(() -> post(reveal), session, session.csrf()).getStatus()).as("still locked").isEqualTo(403);
    assertThat(
      send(control(post(unlock)).header("Cookie", session.cookie()).header(BrowserCsrfComponents.HEADER, session.csrf())
        .content(JSON.createObjectNode().put("currentPassword", PASSWORD).put("code", "123456").toString()))
        .getStatus())
      .as("a code without two-step sign-in").isEqualTo(400);
    assertThat(
      send(control(post(unlock)).header("Cookie", session.cookie()).header(BrowserCsrfComponents.HEADER, session.csrf())
        .content(JSON.createObjectNode().put("currentPassword", PASSWORD).put("extra", "1").toString())).getStatus())
      .isEqualTo(400);
    assertThat(
      send(control(post(unlock)).header("Cookie", session.cookie()).header(BrowserCsrfComponents.HEADER, session.csrf())
        .content(JSON.createObjectNode().put("currentPassword", PASSWORD).toString())).getStatus())
      .isEqualTo(204);
    assertThat(read(() -> post(reveal), session, session.csrf()).getStatus()).as("unlocked").isEqualTo(200);

    // Reveals older than the window no longer count.
    for (int i = 0; i < 9; i++)
      assertThat(read(() -> post(reveal), session, session.csrf()).getStatus()).isEqualTo(200);
    assertThat(read(() -> post(reveal), session, session.csrf()).getStatus()).isEqualTo(403);
    new org.springframework.jdbc.core.JdbcTemplate(data).update(
      "UPDATE browser_session_reveals SET revealed_at = ? WHERE session_digest IN "
        + "(SELECT token_digest FROM auth_sessions WHERE user_id = ?)",
      java.time.OffsetDateTime.now(java.time.ZoneOffset.UTC).minusMinutes(6), owner.userId());
    assertThat(read(() -> post(reveal), session, session.csrf()).getStatus()).as("window passed").isEqualTo(200);

    // Signing out removes the session's count with it.
    assertThat(send(control(post(ApiPaths.BROWSER_LOGOUT)).header("Cookie", session.cookie())
      .header(BrowserCsrfComponents.HEADER, session.csrf()).content("{}")).getStatus()).isEqualTo(204);
    assertThat(
      send(control(post(unlock)).header("Cookie", session.cookie()).header(BrowserCsrfComponents.HEADER, session.csrf())
        .content(JSON.createObjectNode().put("currentPassword", PASSWORD).toString())).getStatus())
      .isEqualTo(401);
  }

  /** ADR-0033 §2: the owner sees their own recent security events, and nobody else's. */
  @Test
  void ownersSeeTheirOwnRecentActivity() throws Exception {
    var owner = accounts.register(UUID.randomUUID() + "@example.invalid", PASSWORD);
    var stranger = accounts.register(UUID.randomUUID() + "@example.invalid", PASSWORD);
    var created = send(post(ApiPaths.VAULT_ITEMS).header("Authorization", "Bearer " + owner.token())
      .contentType("application/json").content("{\"label\":\"Activity target\",\"generate\":true}"));
    String reveal = ApiPaths.VAULT_ITEMS + "/" + body(created).path("id").asText() + "/reveal";
    var session = signIn(owner.email(), PASSWORD);
    assertThat(read(() -> post(reveal), session, session.csrf()).getStatus()).isEqualTo(200);
    assertThat(send(get(ApiPaths.VAULT_ITEMS).header("Authorization", "Bearer " + stranger.token())).getStatus())
      .isEqualTo(200);
    assertThat(send(post(ApiPaths.VAULT_ITEMS).header("Authorization", "Bearer " + stranger.token())
      .contentType("application/json").content("{\"label\":\"Stranger item\",\"generate\":true}")).getStatus())
      .isEqualTo(200);
    context.getBean(dev.keynest.manager.security.SecurityEventStore.class).flush();
    var activity = read(() -> get(ApiPaths.ACCOUNT_ACTIVITY), session, session.csrf());
    assertThat(activity.getStatus()).isEqualTo(200);
    assertThat(activity.getHeader("Cache-Control")).isEqualTo("no-store");
    var events = body(activity).path("events");
    var actions = new java.util.ArrayList<String>();
    events.forEach(event -> {
      actions.add(event.path("action").asText());
      assertThat(event.size()).as("time, action and outcome only").isEqualTo(3);
    });
    assertThat(actions).as("owner-facing actions only").contains("VAULT_REVEAL", "VAULT_CREATE")
      .doesNotContain("VAULT_LIST", "AUTH_ME");
    assertThat(actions.stream().filter("VAULT_CREATE"::equals)).as("not the stranger's item").hasSize(1);
    assertThat(body(activity).path("reveals").asLong()).isEqualTo(1);
    var strangers = body(send(get(ApiPaths.ACCOUNT_ACTIVITY).header("Authorization", "Bearer " + stranger.token())));
    assertThat(strangers.path("events").toString()).contains("VAULT_CREATE").doesNotContain("VAULT_REVEAL")
      .doesNotContain("VAULT_LIST");
    assertThat(strangers.path("reveals").asLong()).isZero();
    assertThat(read(() -> get(ApiPaths.ACCOUNT_ACTIVITY), session, null).getStatus()).as("no CSRF").isEqualTo(403);
    assertThat(send(get(ApiPaths.ACCOUNT_ACTIVITY)).getStatus()).isEqualTo(401);
  }
}
