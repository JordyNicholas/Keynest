package dev.keynest.manager.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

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
abstract class BrowserLifecycleHttpContract {
  private static final String ORIGIN = "https://keynest.example";
  private static final String PASSWORD = "Synthetic browser passphrase!42";
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final Pattern COOKIE = Pattern
    .compile("^(__Host-keynest-(?:session|bootstrap))=([A-Za-z0-9_-]*)(.*)$");

  @Autowired
  MockMvc http;
  @Autowired
  TestAccounts accounts;

  private static MockHttpServletRequestBuilder control(MockHttpServletRequestBuilder request) {
    return request.header("Origin", ORIGIN).header("X-Keynest-Browser", "1").contentType("application/json");
  }

  /** Every request is served as https://keynest.example, so a matching Origin is same-origin as in production. */
  private MockHttpServletResponse send(MockHttpServletRequestBuilder request) throws Exception {
    return http.perform(request.with(served -> {
      served.setScheme("https");
      served.setSecure(true);
      served.setServerName("keynest.example");
      served.setServerPort(443);
      return served;
    })).andReturn().getResponse();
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

  @Test
  void signInDiscoveryAndSignOutWithExactCookiesAndCsrfOnEveryUse() throws Exception {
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

    assertThat(send(
      get(ApiPaths.BROWSER + "/session").header("Cookie", sessionCookie).header(BrowserCsrfComponents.HEADER, csrf))
      .getStatus()).isEqualTo(401);
    assertThat(send(control(post(ApiPaths.BROWSER_LOGOUT)).header("Cookie", sessionCookie)
      .header(BrowserCsrfComponents.HEADER, csrf).content("{}")).getStatus()).isEqualTo(401);
    // A stale session cookie at bootstrap is refused and its tuple expired, never promoted.
    var stale = send(control(post(ApiPaths.BROWSER_BOOTSTRAP)).content("{}").header("Cookie", sessionCookie));
    assertThat(stale.getStatus()).isEqualTo(401);
    assertThat(expires(stale, BrowserCredentialParser.SESSION_COOKIE)).isTrue();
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
    assertThat(send(control(post(ApiPaths.BROWSER_BOOTSTRAP)).content("{\"extra\":1}")).getStatus()).isEqualTo(400);
    assertThat(send(control(post(ApiPaths.BROWSER_BOOTSTRAP + "?x=1")).content("{}")).getStatus()).isEqualTo(400);
    assertThat(send(control(post(ApiPaths.BROWSER + "/logout-all"))
      .header("Cookie", BrowserCredentialParser.SESSION_COOKIE + "=" + "A".repeat(43)).content("{}")).getStatus())
      .as("not in this slice").isEqualTo(404);
    assertThat(send(control(post(ApiPaths.BROWSER + "/unknown")).content("{}")).getStatus()).isEqualTo(404);
    assertThat(send(get(ApiPaths.BROWSER_BOOTSTRAP).header("Origin", ORIGIN)).getStatus()).isEqualTo(405);
    var duplicate = send(
      control(post(ApiPaths.BROWSER_BOOTSTRAP)).content("{}").header("Cookie", BrowserCredentialParser.BOOTSTRAP_COOKIE
        + "=" + "A".repeat(43) + "; " + BrowserCredentialParser.BOOTSTRAP_COOKIE + "=" + "B".repeat(43)));
    assertThat(duplicate.getStatus()).isEqualTo(400);
    assertThat(duplicate.getHeaders("Set-Cookie")).isEmpty();
  }
}
