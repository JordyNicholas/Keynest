package dev.keynest.manager.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.keynest.manager.agent.AgentTestAccess;
import dev.keynest.manager.auth.UserAccountRepository;
import dev.keynest.manager.auth.secondfactor.TestAuthenticator;
import dev.keynest.manager.auth.secondfactor.TotpCodes;
import dev.keynest.manager.http.ApiPaths;
import dev.keynest.manager.security.PasswordHashingService;
import dev.keynest.manager.vault.VaultService;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.bean.override.convention.TestBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * ADR-0044 build step 1 over HTTP, on H2 and PostgreSQL: an agent is approved, collects its token and asks its three
 * questions, and everything that refuses it or ends it. {@code AgentToolsLoggingTest} runs every case again and looks
 * for a secret in the log and in the stored events.
 */
@SpringBootTest(properties = {"keynest.rate-limit.enabled=false", "keynest.second-factor.setup-enabled=true",
  "keynest.login-throttle.failure-limit=50", "keynest.browser-session.enabled=true",
  "keynest.browser-session.origin=https://keynest.example", "keynest.browser-session.lifetime=7d",
  "keynest.browser-session.idle-timeout=8h", "keynest.agent-tools.enabled=true", "keynest.run-tokens.enabled=true",
  "keynest.agent-runs.enabled=true", "keynest.agent-runs.unreviewed=made-up-logins-only"})
@AutoConfigureMockMvc
abstract class AgentToolsHttpContract {
  private static final String ORIGIN = "https://keynest.example";
  private static final String RESOURCE = ORIGIN + "/api/v1/mcp";
  private static final String CLAUDE_CODE = "https://claude.ai/oauth/claude-code-client-metadata";
  private static final String CALLBACK = "http://localhost:51763/callback";
  static final String PASSWORD = "Synthetic agent tools passphrase!42";
  static final String VERIFIER = "synthetic-verifier-ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";
  static final String STATE = "synthetic state/1";
  /** Only ever typed into an agent's question, so it may appear nowhere else. */
  static final String CANARY = "Canary-login-7f3e";
  /** Only ever stored in a Vault. */
  static final String IN_VAULT = "Canary-vault-item-91ab";
  static final String IN_VAULT_PASSWORD = "aB2#cD3$eF4%gH5&jK6*xY7";
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final Pattern COOKIE = Pattern.compile("^(__Host-keynest-(?:session|bootstrap))=([A-Za-z0-9_-]*)");
  static final SecondFactorHttpContract.MutableClock CLOCK = new SecondFactorHttpContract.MutableClock();
  /** Every one-time code and token that any case was given. */
  static final List<String> ISSUED = java.util.Collections.synchronizedList(new ArrayList<>());

  @TestBean(name = "vaultQueryClock", methodName = "testClock")
  Clock clock;
  @Autowired
  private dev.keynest.manager.auth.LoginAttemptLimiter attempts;
  @Autowired
  MockMvc http;
  @Autowired
  JdbcTemplate jdbc;
  @Autowired
  PasswordHashingService passwords;
  @Autowired
  VaultService vault;
  @Autowired
  UserAccountRepository users;
  @Autowired
  RouteAccessCatalog catalog;
  @Autowired
  org.springframework.context.ApplicationContext context;

  private String client;

  static Clock testClock() {
    return CLOCK;
  }

  /** Both databases' runs share this clock in one JVM, and one run moves it by more than the week that events are shown. */
  @BeforeAll
  static void clockFromNow() {
    CLOCK.advance(Duration.between(CLOCK.instant(), Instant.now()).toSeconds());
  }

  @BeforeEach
  void reset() {
    client = "10.80." + java.util.concurrent.ThreadLocalRandom.current().nextInt(256) + "."
      + java.util.concurrent.ThreadLocalRandom.current().nextInt(1, 255);
    CLOCK.advance(120);
    CLOCK.toMidStep();
  }

  // ---- the whole way -------------------------------------------------------------------------------------------------

  @Test
  void anAgentIsApprovedCollectsItsTokenAsksItsQuestionsAndIsDisconnected() throws Exception {
    // What an agent reads first: no token, then the two documents the refusal leads to.
    var stranger = send(call("tools/list", params(), null));
    assertThat(stranger.getStatus()).isEqualTo(401);
    assertThat(stranger.getHeader("WWW-Authenticate"))
      .isEqualTo("Bearer resource_metadata=\"" + RESOURCE + "/metadata\", scope=\"keynest:public-rules\"");
    JsonNode resource = body(send(get(ApiPaths.MCP_METADATA)));
    assertThat(resource.path("resource").asText()).isEqualTo(RESOURCE);
    assertThat(resource.path("authorization_servers").get(0).asText()).isEqualTo(ORIGIN);
    JsonNode issuer = body(send(get(ApiPaths.AGENT_ISSUER_METADATA)));
    assertThat(issuer.path("issuer").asText()).isEqualTo(ORIGIN);
    assertThat(issuer.path("authorization_endpoint").asText()).isEqualTo(ORIGIN + "/connect");
    assertThat(issuer.path("token_endpoint").asText()).isEqualTo(ORIGIN + ApiPaths.AGENTS_TOKEN);
    assertThat(issuer.path("code_challenge_methods_supported").toString()).isEqualTo("[\"S256\"]");
    assertThat(issuer.has("registration_endpoint")).isFalse();

    Owner owner = enabledOwner();
    Signed browser = browserSignIn(owner);
    JsonNode ready = body(checkRequest(browser, query()));
    assertThat(ready.path("status").asText()).isEqualTo("ready");
    assertThat(ready.path("agent").asText()).isEqualTo("Claude Code");
    assertThat(ready.path("known").asBoolean()).isTrue();
    assertThat(ready.path("onThisComputer").asBoolean()).isTrue();
    assertThat(ready.path("returnsTo").asText()).isEqualTo("localhost");
    assertThat(ready.path("alreadyConnected").asInt()).isZero();
    assertThat(ready.path("cancel").asText())
      .isEqualTo(CALLBACK + "?error=access_denied&state=synthetic+state%2F1&iss=https%3A%2F%2Fkeynest.example");
    assertThat(rows(owner)).isZero();

    var approved = approve(browser, null, query(), "7", nextCode(owner));
    assertThat(approved.getStatus()).isEqualTo(200);
    assertThat(approved.getHeader("Cache-Control")).contains("no-store");
    String location = body(approved).path("location").asText();
    assertThat(location).startsWith(CALLBACK + "?code=")
      .endsWith("&state=synthetic+state%2F1&iss=https%3A%2F%2Fkeynest.example");
    String code = code(approved);
    assertThat(list(browser).path("connections").get(0).path("waiting").asBoolean()).isTrue();

    var exchanged = send(exchange(form(code)));
    assertThat(exchanged.getStatus()).isEqualTo(200);
    assertThat(exchanged.getHeader("Cache-Control")).contains("no-store");
    JsonNode issued = body(exchanged);
    String token = issued(issued.path("access_token").asText());
    assertThat(token).startsWith("kna_");
    assertThat(issued.path("token_type").asText()).isEqualTo("Bearer");
    assertThat(issued.path("scope").asText()).isEqualTo("keynest:public-rules");
    assertThat(issued.path("expires_in").asLong()).isBetween(7 * 86_400L - 600, 7 * 86_400L);
    assertThat(issued.has("refresh_token")).isFalse();
    // Nothing stored holds the code or the token.
    assertThat(jdbc.queryForList("SELECT * FROM agent_connections WHERE owner_id = ?", owner.id()).toString())
      .doesNotContain(code, token);

    JsonNode tools = result(send(call("tools/list", params(), token))).path("tools");
    assertThat(tools.findValuesAsText("name")).containsExactly("keynest_builtin_rules", "keynest_website_rules",
      "keynest_status");
    for (JsonNode tool : tools) {
      assertThat(tool.path("annotations").path("readOnlyHint").asBoolean()).isTrue();
      assertThat(tool.path("inputSchema").path("additionalProperties").isBoolean()).isTrue();
      assertThat(tool.path("inputSchema").path("additionalProperties").asBoolean()).isFalse();
    }
    JsonNode builtIn = answer(tool("keynest_builtin_rules", json(), token));
    assertThat(builtIn.path("policies")).hasSize(6);
    for (JsonNode policy : builtIn.path("policies"))
      assertThat(policy.path("rules")).isNotEmpty();
    JsonNode site = answer(tool("keynest_website_rules", json().put("domain", "www.apple.com"), token));
    assertThat(site.path("listed").asBoolean()).isTrue();
    assertThat(site.path("matchedDomain").asText()).isEqualTo("apple.com");
    assertThat(site.path("passwordRules").asText()).contains("minlength");
    JsonNode unlisted = answer(tool("keynest_website_rules", json().put("domain", "not-listed.example"), token));
    assertThat(unlisted.path("listed").asBoolean()).isFalse();
    assertThat(unlisted.toString()).doesNotContain("not-listed");
    assertThat(answer(tool("keynest_status", json(), token)).path("tools")).hasSize(3);

    JsonNode connection = list(browser).path("connections").get(0);
    assertThat(connection.path("waiting").asBoolean()).isFalse();
    assertThat(connection.path("lastUsedOn").asText()).isNotEmpty();
    assertThat(list(browser).toString()).doesNotContain(token, code);
    assertThat(events(owner, "AGENT_APPROVE", "SUCCESS")).isPositive();
    assertThat(events(owner, "AGENT_CONNECT", "SUCCESS")).isPositive();
    assertThat(events(owner, "AGENT_CALL", "SUCCESS")).isPositive();

    var disconnected = send(browserPost(disconnect(connection.path("id").asText()), browser, json()));
    assertThat(disconnected.getStatus()).isEqualTo(200);
    assertThat(send(call("tools/list", params(), token)).getStatus()).isEqualTo(401);
    assertThat(list(browser).path("connections")).isEmpty();
    assertThat(list(browser).path("past").get(0).path("endReason").asText()).isEqualTo("DISCONNECTED");
    assertThat(events(owner, "AGENT_END", "SUCCESS")).isPositive();
    String activity = send(browserGet(ApiPaths.ACCOUNT_ACTIVITY, browser)).getContentAsString();
    assertThat(activity).contains("AGENT_APPROVE", "AGENT_CONNECT", "AGENT_END").doesNotContain("AGENT_CALL");
  }

  /** The older generation of the protocol, as agents in use today speak it. */
  @Test
  void anAgentOfTheOlderVersionIsAnsweredInItsOwnTerms() throws Exception {
    String token = connected(owner());
    var hello = send(older("initialize",
      "{\"protocolVersion\":\"2025-06-18\",\"capabilities\":{},\"clientInfo\":{\"name\":\"a\",\"version\":\"1\"}}",
      token, null));
    assertThat(hello.getStatus()).isEqualTo(200);
    assertThat(result(hello).path("protocolVersion").asText()).isEqualTo("2025-11-25");
    assertThat(result(hello).path("capabilities").toString()).isEqualTo("{\"tools\":{}}");
    assertThat(hello.getHeader("Mcp-Session-Id")).isNull();
    var note = send(post(ApiPaths.MCP).contentType("application/json").header("Authorization", "Bearer " + token)
      .header("MCP-Protocol-Version", "2025-11-25")
      .content("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}"));
    assertThat(note.getStatus()).isEqualTo(202);
    assertThat(note.getContentAsString()).isEmpty();
    assertThat(result(send(older("ping", null, token, "2025-11-25"))).toString()).isEqualTo("{}");
    JsonNode listed = result(send(older("tools/list", null, token, "2025-11-25")));
    assertThat(listed.path("tools")).hasSize(3);
    assertThat(listed.has("resultType")).isFalse();
    JsonNode called = result(send(older("tools/call",
      "{\"name\":\"keynest_website_rules\",\"arguments\":{\"domain\":\"apple.com\"}}", token, "2025-11-25")));
    assertThat(called.path("isError").asBoolean()).isFalse();
    assertThat(JSON.readTree(called.path("content").get(0).path("text").asText()))
      .isEqualTo(called.path("structuredContent"));
    var unknown = send(older("resources/list", null, token, "2025-11-25"));
    assertThat(unknown.getStatus()).isEqualTo(200);
    assertThat(code(body(unknown))).isEqualTo(-32601);
    // Agents try to open a stream first; only a 405 tells them there is none.
    var stream = send(get(ApiPaths.MCP).header("Authorization", "Bearer " + token));
    assertThat(stream.getStatus()).isEqualTo(405);
    assertThat(stream.getHeader("Allow")).isEqualTo("POST");
    // Without a token too: a 401 would read as a refused token.
    assertThat(send(get(ApiPaths.MCP)).getStatus()).isEqualTo(405);
    for (String credential : List.of("Bearer " + token, "Bearer x"))
      assertThat(send(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete(ApiPaths.MCP)
        .header("Authorization", credential)).getStatus()).isEqualTo(405);
  }

  // ---- what the MCP address refuses ----------------------------------------------------------------------------------

  @Test
  void theCurrentVersionRefusesWhatItsHeadersAndBodyDisagreeOn() throws Exception {
    String token = connected(owner());
    var discovered = result(send(call("server/discover", params(), token)));
    assertThat(discovered.path("supportedVersions").toString()).isEqualTo("[\"2026-07-28\",\"2025-11-25\"]");
    assertThat(discovered.path("resultType").asText()).isEqualTo("complete");
    assertThat(discovered.path("cacheScope").asText()).isEqualTo("public");

    refused(mcp(token, body("tools/list", params())).header("Mcp-Method", "tools/list"), 400, -32020);
    refused(mcp(token, body("tools/list", params())).header("MCP-Protocol-Version", "2026-07-28"), 400, -32020);
    refused(mcp(token, body("tools/list", params())).header("MCP-Protocol-Version", "2026-07-28").header("Mcp-Method",
      "tools/call"), 400, -32020);
    var unsupported = refused(mcp(token, body("tools/list", params())).header("MCP-Protocol-Version", "2030-01-01")
      .header("Mcp-Method", "tools/list"), 400, -32022);
    assertThat(unsupported.path("error").path("data").path("requested").asText()).isEqualTo("2030-01-01");
    var odd = refused(mcp(token, body("tools/list", params())).header("MCP-Protocol-Version", CANARY)
      .header("Mcp-Method", "tools/list"), 400, -32022);
    assertThat(odd.toString()).doesNotContain(CANARY);
    refused(mcp(token, body("tools/list", json())).header("MCP-Protocol-Version", "2026-07-28").header("Mcp-Method",
      "tools/list"), 400, -32602);
    refused(call("tools/list", params().put("cursor", "x"), token), 400, -32602);
    refused(call("prompts/list", params(), token), 404, -32601);
    refused(call("tools/call", params().put("name", "keynest_reveal"), token).header("Mcp-Name", "keynest_reveal"), 400,
      -32602);
    refused(call("tools/call", params().put("name", "keynest_status"), token), 400, -32020);
    refused(
      call("tools/call", params().put("name", "keynest_status"), token).header("Mcp-Name", "keynest_builtin_rules"),
      400, -32020);
    // A name may arrive encoded.
    String encoded = "=?base64?" + Base64.getEncoder().encodeToString("keynest_status".getBytes(StandardCharsets.UTF_8))
      + "?=";
    assertThat(
      send(call("tools/call", params().put("name", "keynest_status"), token).header("Mcp-Name", encoded)).getStatus())
      .isEqualTo(200);

    refused(mcp(token, "{not json"), 400, -32700);
    refused(mcp(token, "{\"jsonrpc\":\"2.0\",\"id\":1,\"id\":2,\"method\":\"ping\"}"), 400, -32700);
    refused(mcp(token, "[]"), 400, -32600);
    refused(mcp(token, "{\"jsonrpc\":\"2.0\",\"id\":{},\"method\":\"ping\"}"), 400, -32600);
    refused(mcp(token, "{\"jsonrpc\":\"2.0\",\"method\":\"tools/list\"}"), 400, -32600);
    refused(mcp(token, "[".repeat(100) + "]".repeat(100)), 400, -32700);
    refused(call("tools/list", json().set("_meta", JSON.readTree("{\"a\":".repeat(30) + "1" + "}".repeat(30))), token),
      400, -32700);
    assertThat(send(mcp(token, " ".repeat(17 * 1024))).getStatus()).isEqualTo(413);
    var plain = send(
      post(ApiPaths.MCP).contentType("text/plain").header("Authorization", "Bearer " + token).content("{}"));
    assertThat(plain.getStatus()).isEqualTo(415);
  }

  @Test
  void aWrongInputIsAnsweredWithFixedTextTheAgentCanLearnFrom() throws Exception {
    String token = connected(owner());
    for (String domain : List.of("https://apple.com", "apple.com/" + CANARY, "Apple.com", "10.0.0.1", "[::1]",
      "localhost", "", "a".repeat(300) + ".com", CANARY + "@apple.com", "bücher.example", "apple.com ", "apple .com",
      "apple.com.", ("a".repeat(49) + ".").repeat(5) + "comm")) {
      JsonNode wrong = result(tool("keynest_website_rules", json().put("domain", domain), token));
      assertThat(wrong.path("isError").asBoolean()).as(domain).isTrue();
      assertThat(wrong.has("structuredContent")).isFalse();
      assertThat(wrong.toString()).contains("plain lower-case host name").doesNotContain(CANARY);
    }
    // A question that carries more than the one name is refused whole, so nothing else can be sent along.
    assertThat(result(tool("keynest_website_rules", json().put("domain", "apple.com").put("login", CANARY), token))
      .path("isError").asBoolean()).isTrue();
    assertThat(result(tool("keynest_status", json().put("password", CANARY), token)).toString())
      .contains("no arguments").doesNotContain(CANARY);
  }

  @Test
  void credentialsAreNeverMixed() throws Exception {
    Owner owner = enabledOwner();
    Signed browser = browserSignIn(owner);
    String token = connected(owner, browser);
    // An owner's own credentials open nothing here.
    assertThat(send(post(ApiPaths.MCP).contentType("application/json")
      .header("Authorization", "Bearer " + owner.token()).content(body("tools/list", params()))).getStatus())
      .isEqualTo(401);
    assertThat(send(post(ApiPaths.MCP).contentType("application/json").header("Cookie", browser.cookie())
      .header(BrowserCsrfComponents.HEADER, browser.csrf()).content(body("tools/list", params()))).getStatus())
      .isEqualTo(401);
    var both = send(call("tools/list", params(), token).header("Cookie", browser.cookie()));
    assertThat(both.getStatus()).isEqualTo(400);
    assertThat(error(both)).isEqualTo("ambiguous_credentials");
    assertThat(send(call("tools/list", params(), token).header("Authorization", "Bearer " + token)).getStatus())
      .isEqualTo(400);
    for (String wrong : List.of("Basic " + token, token, "Bearer  " + token, "Bearer " + token + "x", "Bearer kna_",
      "Bearer"))
      assertThat(send(post(ApiPaths.MCP).contentType("application/json").header("Authorization", wrong)
        .content(body("tools/list", params()))).getStatus()).as("credential").isEqualTo(401);
    // A web page can't use a token it got hold of.
    assertThat(error(send(call("tools/list", params(), token).header("Origin", ORIGIN))))
      .isEqualTo("agent_from_browser");
    assertThat(send(call("tools/list", params(), token).header("Sec-Fetch-Site", "same-origin")).getStatus())
      .isEqualTo(403);
    assertThat(send(exchange("grant_type=authorization_code").header("Origin", ORIGIN)).getStatus()).isEqualTo(403);
    assertThat(send(revoke(token).header("Sec-Fetch-Site", "cross-site")).getStatus()).isEqualTo(403);
    // A token in the address is no token.
    assertThat(send(post(ApiPaths.MCP + "?access_token=" + token).contentType("application/json")
      .content(body("tools/list", params()))).getStatus()).isEqualTo(401);

    // An agent's token opens nothing but the MCP address.
    for (String path : List.of(ApiPaths.VAULT_ITEMS, ApiPaths.ACCOUNT_AGENTS, ApiPaths.ACCOUNT_ACTIVITY,
      ApiPaths.VAULT_OVERVIEW))
      assertThat(send(get(path).header("Authorization", "Bearer " + token)).getStatus()).as(path).isEqualTo(401);
    for (String path : List.of(ApiPaths.AUTH_ME, ApiPaths.VAULT_SEARCH, ApiPaths.ACCOUNT_AGENTS_APPROVE,
      ApiPaths.VAULT_HEALTH, ApiPaths.AI_EXPLAIN))
      assertThat(
        send(post(path).contentType("application/json").content("{}").header("Authorization", "Bearer " + token))
          .getStatus())
        .as(path).isEqualTo(401);
  }

  /** Every route there is, so a new one can't open to agents unnoticed. */
  @Test
  void anAgentsTokenOpensNoOtherRouteInTheCatalog() throws Exception {
    Owner owner = owner();
    String token = connected(owner);
    int refused = 0;
    for (var route : catalog.routes()) {
      if (route.access() != RouteAccessCatalog.Access.AUTHENTICATED
        && route.access() != RouteAccessCatalog.Access.RUN_TOKEN)
        continue;
      String path = route.pattern().replaceAll("\\{[^}]+}", UUID.randomUUID().toString());
      var request = org.springframework.test.web.servlet.request.MockMvcRequestBuilders
        .request(org.springframework.http.HttpMethod.valueOf(route.method()), path).contentType("application/json")
        .content("{}").header("Authorization", "Bearer " + token);
      assertThat(send(request).getStatus()).as(route.method() + " " + path).isEqualTo(401);
      refused++;
    }
    assertThat(refused).isGreaterThan(40);
    // A tool that takes an optional owner refuses it, as any unknown token; a public route ignores it.
    assertThat(send(get(ApiPaths.TOOLS_POLICY).header("Authorization", "Bearer " + token)).getStatus()).isEqualTo(401);
    assertThat(send(get(ApiPaths.TOOLS_HEALTH).header("Authorization", "Bearer " + token)).getContentAsString())
      .isEqualTo(send(get(ApiPaths.TOOLS_HEALTH)).getContentAsString());
    // And only one route takes an agent's token at all.
    assertThat(catalog.routes().stream().filter(route -> route.access() == RouteAccessCatalog.Access.AGENT))
      .extracting(RouteAccessCatalog.Route::pattern).containsExactly(ApiPaths.MCP);
  }

  /** The same question from an owner with a full Vault and from one with none is answered with the same bytes. */
  @Test
  void nothingOfTheOwnersReachesAnAnswer() throws Exception {
    Owner full = enabledOwner();
    // Every field an item has, put in without a request, so that nothing but an agent's call could write it to a log.
    vault.create(users.findById(full.id()).orElseThrow(),
      new VaultService.CreateVaultItemRequest(IN_VAULT,
        "https://" + IN_VAULT.toLowerCase(java.util.Locale.ROOT) + ".example", IN_VAULT, IN_VAULT_PASSWORD, false, null,
        null, null, null, null, null, "minlength: 21; maxlength: 77;"));
    String fullToken = connected(full);
    String emptyToken = connected(owner());
    for (String[] question : new String[][]{{"keynest_builtin_rules", "{}"}, {"keynest_status", "{}"},
      {"keynest_website_rules", "{\"domain\":\"apple.com\"}"},
      {"keynest_website_rules", "{\"domain\":\"other.example\"}"}}) {
      String first = send(toolCall(question[0], (ObjectNode) JSON.readTree(question[1]), fullToken))
        .getContentAsString();
      String second = send(toolCall(question[0], (ObjectNode) JSON.readTree(question[1]), emptyToken))
        .getContentAsString();
      assertThat(first).isEqualTo(second);
      for (String mark : List.of(IN_VAULT, IN_VAULT_PASSWORD, full.email(), full.id().toString()))
        assertThat(first).doesNotContain(disguises(mark));
      assertThat(first).doesNotContain("minlength: 21", IN_VAULT.toLowerCase(java.util.Locale.ROOT));
    }
  }

  // ---- the request on the approval page ------------------------------------------------------------------------------

  @Test
  void aRequestStaysOnThePageUntilTheAgentAndItsAddressAreKnown() throws Exception {
    Owner owner = owner();
    Signed browser = browserSignInPasswordOnly(owner.email());
    for (var wrong : Map
      .of("UNKNOWN_AGENT", with("client_id", "https://evil.example/agent"), "RETURN_ADDRESS",
        with("redirect_uri", "http://localhost.evil.example/callback"), "UNREADABLE", query() + "&client_id=twice")
      .entrySet()) {
      JsonNode refused = body(checkRequest(browser, wrong.getValue()));
      assertThat(refused.path("status").asText()).isEqualTo("refused");
      assertThat(refused.path("problem").asText()).isEqualTo(wrong.getKey());
      assertThat(refused.has("location")).isFalse();
      assertThat(body(approve(browser, null, wrong.getValue(), "7", null)).path("status").asText())
        .isEqualTo("refused");
    }
    for (String address : List.of("https://localhost/callback", "http://localhost/callback/", "http://localhost/other",
      "http://user@localhost/callback", "http://localhost/callback#x", "http://127.0.0.1.evil.example/callback",
      "http://localhost:51763/callback?x=1"))
      assertThat(body(checkRequest(browser, with("redirect_uri", address))).path("problem").asText()).as(address)
        .isEqualTo("RETURN_ADDRESS");
    // Everything else goes back to the agent, with OAuth's own code.
    for (String[] wrong : new String[][]{{"response_type", "token", "unsupported_response_type"},
      {"code_challenge", "short", "invalid_request"}, {"code_challenge_method", "plain", "invalid_request"},
      {"scope", "vault", "invalid_scope"}, {"resource", "https://other.example/api/v1/mcp", "invalid_target"}}) {
      JsonNode back = body(checkRequest(browser, with(wrong[0], wrong[1])));
      assertThat(back.path("status").asText()).as(wrong[0]).isEqualTo("return");
      assertThat(back.path("location").asText()).startsWith(CALLBACK + "?error=" + wrong[2] + "&state=");
    }
    // Asking is only for a page the owner is signed in to.
    Owner bearer = enabledOwner();
    var asked = send(post(ApiPaths.ACCOUNT_AGENTS_CHECK).contentType("application/json")
      .header("Authorization", "Bearer " + bearer.token()).content(json().put("query", query()).toString()));
    assertThat(asked.getStatus()).isEqualTo(403);
    assertThat(error(asked)).isEqualTo("AGENT_BROWSER_SESSION_REQUIRED");
    assertThat(send(post(ApiPaths.ACCOUNT_AGENTS_CHECK).contentType("application/json")
      .content(json().put("query", query()).toString())).getStatus()).isEqualTo(401);
  }

  @Test
  void approvingTakesAFreshPasswordAndTheSecondStep() throws Exception {
    Owner owner = enabledOwner();
    Signed browser = browserSignIn(owner);
    assertThat(error(approve(browser, null, query(), "7", null))).isEqualTo("AGENT_SECOND_STEP_NEEDED");
    assertThat(error(approve(browser, null, query(), "7", wrongCode(owner)))).isEqualTo("AGENT_CODE_INCORRECT");
    String used = nextCode(owner);
    assertThat(approve(browser, null, query(), "1", used).getStatus()).isEqualTo(200);
    assertThat(error(approve(browser, null, query(), "1", used))).isEqualTo("AGENT_CODE_ALREADY_USED");
    assertThat(error(approve(browser, null, query(), "2", nextCode(owner)))).isEqualTo("AGENT_INVALID_REQUEST");
    ObjectNode wrongPassword = json().put("query", query()).put("days", "7").put("password", "Wrong passphrase!42")
      .put("code", nextCode(owner));
    assertThat(error(send(browserPost(ApiPaths.ACCOUNT_AGENTS_APPROVE, browser, wrongPassword))))
      .isEqualTo("AGENT_PASSWORD_INCORRECT");
    // No CSRF value, and a bearer session.
    ObjectNode right = json().put("query", query()).put("days", "7").put("password", PASSWORD).put("code",
      nextCode(owner));
    assertThat(send(post(ApiPaths.ACCOUNT_AGENTS_APPROVE).contentType("application/json").header("Origin", ORIGIN)
      .header("Cookie", browser.cookie()).content(right.toString())).getStatus()).isEqualTo(403);
    var bearer = send(post(ApiPaths.ACCOUNT_AGENTS_APPROVE).contentType("application/json")
      .header("Authorization", "Bearer " + owner.token()).content(right.toString()));
    assertThat(error(bearer)).isEqualTo("AGENT_BROWSER_SESSION_REQUIRED");
    assertThat(rows(owner)).isEqualTo(1);

    // A passkey made for this step, and not for another.
    TestAuthenticator authenticator = addPasskey(owner, browser);
    ObjectNode passkey = json().put("query", query()).put("days", "7").put("password", PASSWORD);
    assertThat(error(send(browserPost(ApiPaths.ACCOUNT_AGENTS_APPROVE, browser,
      passkey.deepCopy().put("passkey", authenticator.sign(check(browser, "unlock")))))))
      .isEqualTo("AGENT_PASSKEY_INCORRECT");
    assertThat(send(browserPost(ApiPaths.ACCOUNT_AGENTS_APPROVE, browser,
      passkey.deepCopy().put("passkey", authenticator.sign(check(browser, "agent-approve"))))).getStatus())
      .isEqualTo(200);
    // With Passkey required on, a code no longer approves. A recovery code never does.
    assertThat(send(browserPost(ApiPaths.ACCOUNT_PASSKEYS_REQUIRED, browser, json().put("required", true)
      .put("password", PASSWORD).put("passkey", authenticator.sign(check(browser, "required"))))).getStatus())
      .isEqualTo(200);
    assertThat(error(approve(browser, null, query(), "7", nextCode(owner)))).isEqualTo("AGENT_PASSKEY_REQUIRED");
    assertThat(error(send(browserPost(ApiPaths.ACCOUNT_AGENTS_APPROVE, browser,
      passkey.deepCopy().put("recoveryCode", owner.recovery().getFirst()))))).isEqualTo("AGENT_INVALID_REQUEST");
  }

  @Test
  void fiveWrongAnswersCloseApprovingUntilTheNextBrowserSignIn() throws Exception {
    Owner owner = enabledOwner();
    Signed browser = browserSignIn(owner);
    Signed other = browserSignIn(owner);
    for (int i = 0; i < 5; i++)
      assertThat(error(approve(i % 2 == 0 ? browser : other, null, query(), "7", wrongCode(owner))))
        .isEqualTo("AGENT_CODE_INCORRECT");
    assertThat(error(approve(browser, null, query(), "7", nextCode(owner)))).isEqualTo("AGENT_APPROVAL_CLOSED");
    assertThat(error(approve(other, null, query(), "7", nextCode(owner)))).isEqualTo("AGENT_APPROVAL_CLOSED");
    // A bearer sign-in doesn't open it again; a browser sign-in does.
    bearerSignIn(owner);
    assertThat(error(approve(browser, null, query(), "7", nextCode(owner)))).isEqualTo("AGENT_APPROVAL_CLOSED");
    Signed fresh = browserSignIn(owner);
    assertThat(approve(fresh, null, query(), "7", nextCode(owner)).getStatus()).isEqualTo(200);
    assertThat(wrongAnswers(owner)).isZero();

    // Without two-step sign-in the password alone is the proof, and wrong ones count the same.
    Owner plain = owner();
    Signed page = browserSignInPasswordOnly(plain.email());
    ObjectNode wrong = json().put("query", query()).put("days", "7").put("password", "Wrong passphrase!42");
    for (int i = 0; i < 5; i++)
      assertThat(error(send(browserPost(ApiPaths.ACCOUNT_AGENTS_APPROVE, page, wrong))))
        .isEqualTo("AGENT_PASSWORD_INCORRECT");
    assertThat(error(approve(page, null, query(), "7", null))).isEqualTo("AGENT_APPROVAL_CLOSED");
    assertThat(approve(browserSignInPasswordOnly(plain.email()), null, query(), "7", null).getStatus()).isEqualTo(200);
  }

  /** ADR-0033 §2: wrong passwords on any step of the session pause approving too, without counting as a wrong answer. */
  @Test
  void tooManyWrongPasswordsInTheSessionPauseApproving() throws Exception {
    Owner owner = owner();
    Signed browser = browserSignInPasswordOnly(owner.email());
    String digest = jdbc.queryForObject(
      "SELECT token_digest FROM auth_sessions WHERE user_id = ? AND transport_kind = 'BROWSER_COOKIE'", String.class,
      owner.id());
    // These tests raise the limit to 50.
    for (int i = 0; i < 50; i++)
      try (var attempt = attempts.beginSessionPassword(digest)) {
        attempt.failed();
      }
    var paused = approve(browser, null, query(), "7", null);
    assertThat(paused.getStatus()).isEqualTo(429);
    assertThat(error(paused)).isEqualTo("RATE_LIMITED");
    assertThat(Integer.parseInt(paused.getHeader("Retry-After"))).isBetween(1, 30);
    assertThat(paused.getHeader("Cache-Control")).contains("no-store");
    assertThat(wrongAnswers(owner)).isZero();
    assertThat(
      jdbc.queryForObject("SELECT COUNT(*) FROM agent_connections WHERE owner_id = ?", Integer.class, owner.id()))
      .isZero();
  }

  @Test
  void answersSentTogetherShareTheSameFive() throws Exception {
    Owner owner = enabledOwner();
    Signed browser = browserSignIn(owner);
    String wrong = wrongCode(owner);
    Callable<String> guess = () -> error(approve(browser, null, query(), "7", wrong));
    var answers = together(guess, guess, guess, guess, guess, guess, guess, guess);
    assertThat(answers.stream().filter("AGENT_CODE_INCORRECT"::equals).count()).isLessThanOrEqualTo(5);
    assertThat(wrongAnswers(owner)).isLessThanOrEqualTo(5);
    assertThat(rows(owner)).isZero();
  }

  @Test
  void anOwnerHasAtMostTenAgentsAtATime() throws Exception {
    Owner owner = owner();
    Signed browser = browserSignInPasswordOnly(owner.email());
    for (int i = 0; i < 10; i++)
      assertThat(approve(browser, null, query(), "30", null).getStatus()).isEqualTo(200);
    var tooMany = approve(browser, null, query(), "30", null);
    assertThat(tooMany.getStatus()).isEqualTo(409);
    assertThat(error(tooMany)).isEqualTo("AGENT_TOO_MANY_CONNECTIONS");
    // The ten codes that nobody collected free their places after a minute.
    CLOCK.advance(61);
    for (int i = 0; i < 9; i++)
      assertThat(approve(browser, null, query(), "30", null).getStatus()).isEqualTo(200);
    // One place left, and two approvals at the same moment.
    Callable<Integer> last = () -> approve(browser, null, query(), "30", null).getStatus();
    assertThat(together(last, last)).containsExactlyInAnyOrder(200, 409);
  }

  // ---- the exchange --------------------------------------------------------------------------------------------------

  @Test
  void aCodeIsForOneAgentOneSecretOneAddressAndOneUse() throws Exception {
    Owner owner = owner();
    Signed browser = browserSignInPasswordOnly(owner.email());
    String code = code(approve(browser, null, query(), "7", null));
    for (String[] wrong : new String[][]{{"code_verifier", "x".repeat(50), "invalid_grant"},
      {"client_id", "https://evil.example/agent", "invalid_grant"},
      {"redirect_uri", "http://localhost:9/callback", "invalid_grant"},
      {"code", "A".repeat(code.length()), "invalid_grant"}, {"resource", ORIGIN, "invalid_target"},
      {"grant_type", "refresh_token", "unsupported_grant_type"}, {"code_verifier", "", "invalid_request"}}) {
      Map<String, String> fields = fields(code);
      fields.put(wrong[0], wrong[1]);
      var refused = send(exchange(encode(fields)));
      assertThat(refused.getStatus()).as(wrong[0]).isEqualTo(400);
      assertThat(error(refused)).as(wrong[0]).isEqualTo(wrong[2]);
    }
    assertThat(error(send(exchange(form(code) + "&client_secret=x")))).isEqualTo("invalid_client");
    assertThat(error(send(exchange(form(code)).header("Authorization", "Basic x")))).isEqualTo("invalid_client");
    assertThat(error(send(exchange(form(code) + "&code=" + code)))).isEqualTo("invalid_request");
    assertThat(error(send(post(ApiPaths.AGENTS_TOKEN).contentType("application/json").content("{}"))))
      .isEqualTo("invalid_request");
    assertThat(send(exchange("a=" + "x".repeat(5000))).getStatus()).isEqualTo(413);

    // None of those used the code up. The right one works once; a second time means that someone copied both parts.
    String token = issued(body(send(exchange(form(code)))).path("access_token").asText());
    assertThat(send(call("tools/list", params(), token)).getStatus()).isEqualTo(200);
    assertThat(error(send(exchange(form(code))))).isEqualTo("invalid_grant");
    assertThat(send(call("tools/list", params(), token)).getStatus()).isEqualTo(401);
    assertThat(list(browser).path("past").get(0).path("endReason").asText()).isEqualTo("CODE_REUSED");

    String late = code(approve(browser, null, query(), "7", null));
    CLOCK.advance(61);
    assertThat(error(send(exchange(form(late))))).isEqualTo("invalid_grant");
    assertThat(list(browser).path("past").get(0).path("endReason").asText()).isEqualTo("NEVER_USED");
  }

  @Test
  void twoExchangesAtOnceNeverGiveTwoTokens() throws Exception {
    Owner owner = owner();
    Signed browser = browserSignInPasswordOnly(owner.email());
    String code = code(approve(browser, null, query(), "7", null));
    Callable<MockHttpServletResponse> exchange = () -> send(exchange(form(code)));
    var answers = together(exchange, exchange, exchange);
    assertThat(answers.stream().filter(answer -> answer.getStatus() == 200).count()).isEqualTo(1);
    // Using the code again ended the connection, so the one token is dead too.
    for (var answer : answers)
      if (answer.getStatus() == 200)
        assertThat(send(call("tools/list", params(), issued(body(answer).path("access_token").asText()))).getStatus())
          .isEqualTo(401);
  }

  // ---- what ends a connection ----------------------------------------------------------------------------------------

  @Test
  void everythingThatShouldEndAConnectionDoes() throws Exception {
    // Its time is over.
    Owner owner = owner();
    Signed browser = browserSignInPasswordOnly(owner.email());
    String token = connected(owner, browser);
    CLOCK.advance(7 * 86_400L);
    assertThat(send(call("tools/list", params(), token)).getStatus()).isEqualTo(401);
    AgentTestAccess.sweep(context);
    assertThat(reason(owner)).isEqualTo("EXPIRED");
    assertThat(events(owner, "AGENT_END", "SUCCESS")).isEqualTo(1);
    AgentTestAccess.sweep(context);
    assertThat(events(owner, "AGENT_END", "SUCCESS")).isEqualTo(1);

    // The agent hands it back. The answer never says whether the token was real.
    Owner second = owner();
    token = connected(second);
    assertThat(send(revoke(token)).getStatus()).isEqualTo(200);
    assertThat(send(revoke(token)).getStatus()).isEqualTo(200);
    assertThat(send(revoke("kna_unknown")).getStatus()).isEqualTo(200);
    assertThat(send(call("tools/list", params(), token)).getStatus()).isEqualTo(401);
    assertThat(reason(second)).isEqualTo("SIGNED_OUT");

    // The password changes, or the owner signs out everywhere.
    Owner third = owner();
    Signed thirdBrowser = browserSignInPasswordOnly(third.email());
    token = connected(third, thirdBrowser);
    assertThat(changePassword(thirdBrowser, PASSWORD, "Another synthetic passphrase!43").getStatus()).isLessThan(300);
    assertThat(send(call("tools/list", params(), token)).getStatus()).isEqualTo(401);
    assertThat(reason(third)).isEqualTo("OWNER_SIGNED_OUT");
    Owner fourth = enabledOwner();
    token = connected(fourth);
    assertThat(send(post(ApiPaths.AUTH_LOGOUT_ALL).contentType("application/json")
      .content(json().put("accountPassword", PASSWORD).toString()).header("Authorization", "Bearer " + fourth.token()))
      .getStatus()).isLessThan(300);
    assertThat(send(call("tools/list", params(), token)).getStatus()).isEqualTo(401);

    // Signing out of one browser doesn't: the approval was for days, not for that session.
    Owner fifth = owner();
    Signed fifthBrowser = browserSignInPasswordOnly(fifth.email());
    token = connected(fifth, fifthBrowser);
    send(control(post(ApiPaths.BROWSER_LOGOUT)).header("Cookie", fifthBrowser.cookie())
      .header(BrowserCsrfComponents.HEADER, fifthBrowser.csrf()).content("{}"));
    assertThat(send(call("tools/list", params(), token)).getStatus()).isEqualTo(200);
    // The account is deleted, and its agents with it.
    jdbc.update("DELETE FROM users WHERE id = ?", fifth.id());
    assertThat(send(call("tools/list", params(), token)).getStatus()).isEqualTo(401);
    assertThat(rows(fifth)).isZero();
  }

  /** What a start finds different, and what the clean-up job deletes in the end. */
  @Test
  void aStartEndsWhatThisKeynestNoLongerAllowsAndOldEndingsAreDeleted() throws Exception {
    Owner moved = owner();
    String movedToken = connected(moved);
    Owner delisted = owner();
    String delistedToken = connected(delisted);
    Owner kept = owner();
    String keptToken = connected(kept);
    jdbc.update("UPDATE agent_connections SET resource = 'https://old.example/api/v1/mcp' WHERE owner_id = ?",
      moved.id());
    jdbc.update("UPDATE agent_connections SET client_id = 'https://delisted.example/agent' WHERE owner_id = ?",
      delisted.id());
    // Refused even before a start has ended them.
    assertThat(send(call("tools/list", params(), movedToken)).getStatus()).isEqualTo(401);
    assertThat(send(call("tools/list", params(), delistedToken)).getStatus()).isEqualTo(401);
    AgentTestAccess.start(context);
    assertThat(reason(moved)).isEqualTo("ADDRESS_CHANGED");
    assertThat(reason(delisted)).isEqualTo("AGENT_REMOVED");
    assertThat(send(call("tools/list", params(), keptToken)).getStatus()).isEqualTo(200);
    AgentTestAccess.sweep(context);
    assertThat(events(moved, "AGENT_END", "SUCCESS")).isEqualTo(1);

    // The row stays as long as events are kept, 90 days, and then goes.
    jdbc.update("UPDATE agent_connections SET ended_at = ? WHERE owner_id = ?",
      CLOCK.instant().minus(Duration.ofDays(89)).atOffset(ZoneOffset.UTC), moved.id());
    jdbc.update("UPDATE agent_connections SET ended_at = ? WHERE owner_id = ?",
      CLOCK.instant().minus(Duration.ofDays(91)).atOffset(ZoneOffset.UTC), delisted.id());
    AgentTestAccess.sweep(context);
    assertThat(List.of(rows(moved), rows(delisted), rows(kept))).containsExactly(1, 0, 1);
  }

  @Test
  void everyEndingIsRecordedOnceHoweverTheAddressIsSpelled() throws Exception {
    Owner owner = owner();
    Signed browser = browserSignInPasswordOnly(owner.email());
    String token = connected(owner, browser);
    var spelled = post(java.net.URI.create("/api/v1/agents/revok%65")).contentType("application/x-www-form-urlencoded")
      .content("token=" + token);
    assertThat(send(spelled).getStatus()).isEqualTo(200);
    assertThat(send(call("tools/list", params(), token)).getStatus()).isEqualTo(401);
    assertThat(events(owner, "AGENT_END", "SUCCESS")).isEqualTo(1);

    connected(owner, browser);
    String id = list(browser).path("connections").get(0).path("id").asText();
    for (int i = 0; i < 3; i++)
      assertThat(send(browserPost(disconnect(id), browser, json())).getStatus()).isEqualTo(200);
    send(revoke("kna_unknown"));
    // A later event of the owner's is stored after all of those, so their count is final.
    connected(owner, browser);
    for (int i = 0; i < 50 && count(owner, "AGENT_CONNECT") < 3; i++)
      Thread.sleep(100);
    assertThat(count(owner, "AGENT_CONNECT")).isEqualTo(3);
    assertThat(count(owner, "AGENT_END")).isEqualTo(2);
    assertThat(
      jdbc.queryForObject("SELECT COUNT(*) FROM security_events WHERE action = 'AGENT_END' AND account_id IS NULL "
        + "AND outcome = 'SUCCESS'", Integer.class))
      .isZero();
  }

  @Test
  void anotherOwnerCanNeitherSeeNorEndAConnection() throws Exception {
    Owner owner = owner();
    Signed browser = browserSignInPasswordOnly(owner.email());
    String token = connected(owner, browser);
    String id = list(browser).path("connections").get(0).path("id").asText();
    Signed stranger = browserSignInPasswordOnly(owner().email());
    assertThat(list(stranger).path("connections")).isEmpty();
    var refused = send(browserPost(disconnect(id), stranger, json()));
    var missing = send(browserPost(disconnect(UUID.randomUUID().toString()), stranger, json()));
    var malformed = send(browserPost(disconnect("not-an-id"), stranger, json()));
    assertThat(List.of(refused.getStatus(), missing.getStatus(), malformed.getStatus())).containsOnly(404);
    assertThat(refused.getContentAsString()).isEqualTo(missing.getContentAsString());
    assertThat(send(call("tools/list", params(), token)).getStatus()).isEqualTo(200);
  }

  // ---- agents added by hand ------------------------------------------------------------------------------------------

  @Test
  void anAgentAddedByHandWorksForItsOwnerOnlyAndEndsWhenRemoved() throws Exception {
    Owner owner = owner();
    Signed browser = browserSignInPasswordOnly(owner.email());
    var added = body(send(browserPost(ApiPaths.ACCOUNT_AGENTS_ADDED, browser,
      json().put("name", "  My   editor ").put("returnAddress", "https://editor.example/back?x=1"))));
    assertThat(added.path("name").asText()).isEqualTo("My editor");
    String clientId = added.path("clientId").asText();
    String asked = with("client_id", clientId).replace(encoded(CALLBACK), encoded("https://editor.example/back?x=1"));
    JsonNode ready = body(checkRequest(browser, asked));
    assertThat(ready.path("known").asBoolean()).isFalse();
    assertThat(ready.path("returnsTo").asText()).isEqualTo("editor.example");
    Signed stranger = browserSignInPasswordOnly(owner().email());
    assertThat(body(checkRequest(stranger, asked)).path("problem").asText()).isEqualTo("UNKNOWN_AGENT");

    var approved = approve(browser, null, asked, "1", null);
    assertThat(body(approved).path("location").asText()).startsWith("https://editor.example/back?x=1&code=");
    Map<String, String> fields = fields(code(approved));
    fields.put("client_id", clientId);
    fields.put("redirect_uri", "https://editor.example/back?x=1");
    String token = issued(body(send(exchange(encode(fields)))).path("access_token").asText());
    assertThat(send(call("tools/list", params(), token)).getStatus()).isEqualTo(200);
    String remove = ApiPaths.ACCOUNT_AGENTS_ADDED + "/" + added.path("id").asText() + "/remove";
    assertThat(send(browserPost(remove, stranger, json())).getStatus()).isEqualTo(404);
    assertThat(send(browserPost(remove, browser, json())).getStatus()).isEqualTo(200);
    assertThat(send(call("tools/list", params(), token)).getStatus()).isEqualTo(401);
    assertThat(reason(owner)).isEqualTo("AGENT_REMOVED");

    for (String address : List.of("http://editor.example/", "https://10.0.0.1/", "javascript:alert(1)",
      "https://a.b/#x"))
      assertThat(error(send(
        browserPost(ApiPaths.ACCOUNT_AGENTS_ADDED, browser, json().put("name", "x").put("returnAddress", address)))))
        .as(address).isEqualTo("AGENT_RETURN_ADDRESS");
    assertThat(error(send(browserPost(ApiPaths.ACCOUNT_AGENTS_ADDED, browser,
      json().put("name", "\u202Eevil").put("returnAddress", "https://a.example/"))))).isEqualTo("AGENT_NAME");
    for (int i = 0; i < 10; i++)
      assertThat(send(browserPost(ApiPaths.ACCOUNT_AGENTS_ADDED, browser,
        json().put("name", "n" + i).put("returnAddress", "https://a.example/"))).getStatus()).isEqualTo(200);
    assertThat(error(send(browserPost(ApiPaths.ACCOUNT_AGENTS_ADDED, browser,
      json().put("name", "n").put("returnAddress", "https://a.example/"))))).isEqualTo("AGENT_TOO_MANY_ADDED");
  }

  // ---- helpers -------------------------------------------------------------------------------------------------------

  /** A value as it is, and in the forms it could slip out in. */
  static String[] disguises(String value) {
    byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
    return new String[]{value, Base64.getEncoder().withoutPadding().encodeToString(bytes),
      Base64.getUrlEncoder().withoutPadding().encodeToString(bytes), java.util.HexFormat.of().formatHex(bytes),
      URLEncoder.encode(value, StandardCharsets.UTF_8), new StringBuilder(value).reverse().toString()};
  }

  private static Map<String, String> asked() {
    Map<String, String> asked = new java.util.LinkedHashMap<>();
    asked.put("response_type", "code");
    asked.put("client_id", CLAUDE_CODE);
    asked.put("redirect_uri", CALLBACK);
    asked.put("code_challenge", challenge());
    asked.put("code_challenge_method", "S256");
    asked.put("state", STATE);
    asked.put("scope", "keynest:public-rules");
    asked.put("resource", RESOURCE);
    return asked;
  }

  private static String query() {
    return encode(asked());
  }

  private static String with(String name, String value) {
    Map<String, String> changed = asked();
    changed.put(name, value);
    return encode(changed);
  }

  private static Map<String, String> fields(String code) {
    return new HashMap<>(Map.of("grant_type", "authorization_code", "code", code, "client_id", CLAUDE_CODE,
      "redirect_uri", CALLBACK, "code_verifier", VERIFIER, "resource", RESOURCE));
  }

  private static String form(String code) {
    return encode(fields(code));
  }

  private static String encode(Map<String, String> fields) {
    return fields.entrySet().stream().map(field -> field.getKey() + "=" + encoded(field.getValue()))
      .collect(java.util.stream.Collectors.joining("&"));
  }

  private static String encoded(String value) {
    return URLEncoder.encode(value, StandardCharsets.UTF_8);
  }

  private static String challenge() {
    try {
      return Base64.getUrlEncoder().withoutPadding()
        .encodeToString(MessageDigest.getInstance("SHA-256").digest(VERIFIER.getBytes(StandardCharsets.US_ASCII)));
    } catch (java.security.NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    }
  }

  private static String issued(String secret) {
    assertThat(secret).isNotEmpty();
    ISSUED.add(secret);
    return secret;
  }

  private static String code(MockHttpServletResponse approved) throws Exception {
    assertThat(approved.getStatus()).as(approved.getContentAsString()).isEqualTo(200);
    Matcher match = Pattern.compile("[?&]code=([^&]+)").matcher(body(approved).path("location").asText());
    assertThat(match.find()).isTrue();
    return issued(URLDecoder.decode(match.group(1), StandardCharsets.UTF_8));
  }

  private static int code(JsonNode answer) {
    return answer.path("error").path("code").asInt();
  }

  private MockHttpServletResponse checkRequest(Signed browser, String query) throws Exception {
    return send(browserPost(ApiPaths.ACCOUNT_AGENTS_CHECK, browser, json().put("query", query)));
  }

  private MockHttpServletResponse approve(Signed browser, Owner ignored, String query, String days, String code)
    throws Exception {
    ObjectNode content = json().put("query", query).put("days", days).put("password", PASSWORD);
    if (code != null)
      content.put("code", code);
    return send(browserPost(ApiPaths.ACCOUNT_AGENTS_APPROVE, browser, content));
  }

  /** The token of a newly connected agent of this owner. */
  private String connected(Owner owner) throws Exception {
    return connected(owner, owner.secret() == null ? browserSignInPasswordOnly(owner.email()) : browserSignIn(owner));
  }

  private String connected(Owner owner, Signed browser) throws Exception {
    String code = code(approve(browser, owner, query(), "7", owner.secret() == null ? null : nextCode(owner)));
    var exchanged = send(exchange(form(code)));
    assertThat(exchanged.getStatus()).isEqualTo(200);
    return issued(body(exchanged).path("access_token").asText());
  }

  private static MockHttpServletRequestBuilder exchange(String form) {
    return post(ApiPaths.AGENTS_TOKEN).contentType("application/x-www-form-urlencoded").content(form);
  }

  private static MockHttpServletRequestBuilder revoke(String token) {
    return post(ApiPaths.AGENTS_REVOKE).contentType("application/x-www-form-urlencoded")
      .content("token=" + encoded(token));
  }

  private JsonNode list(Signed browser) throws Exception {
    var answer = send(browserGet(ApiPaths.ACCOUNT_AGENTS, browser));
    assertThat(answer.getStatus()).isEqualTo(200);
    return body(answer);
  }

  private static String disconnect(String id) {
    return ApiPaths.ACCOUNT_AGENTS + "/" + id + "/disconnect";
  }

  /** The parts that the current version of the protocol wants in every request. */
  private static ObjectNode params() {
    ObjectNode params = json();
    params.putObject("_meta").put("io.modelcontextprotocol/protocolVersion", "2026-07-28")
      .putObject("io.modelcontextprotocol/clientCapabilities");
    return params;
  }

  private static String body(String method, ObjectNode params) {
    ObjectNode message = json().put("jsonrpc", "2.0").put("id", 7).put("method", method);
    message.set("params", params);
    return message.toString();
  }

  private static MockHttpServletRequestBuilder mcp(String token, String content) {
    var request = post(ApiPaths.MCP).contentType("application/json").content(content);
    return token == null ? request : request.header("Authorization", "Bearer " + token);
  }

  private static MockHttpServletRequestBuilder call(String method, ObjectNode params, String token) {
    return mcp(token, body(method, params)).header("MCP-Protocol-Version", "2026-07-28").header("Mcp-Method", method);
  }

  private static MockHttpServletRequestBuilder older(String method, String params, String token, String version) {
    var request = mcp(token, "{\"jsonrpc\":\"2.0\",\"id\":\"a\",\"method\":\"" + method + "\""
      + (params == null ? "" : ",\"params\":" + params) + "}");
    return version == null ? request : request.header("MCP-Protocol-Version", version);
  }

  private static MockHttpServletRequestBuilder toolCall(String name, ObjectNode arguments, String token) {
    ObjectNode params = params().put("name", name);
    params.set("arguments", arguments);
    return call("tools/call", params, token).header("Mcp-Name", name);
  }

  private MockHttpServletResponse tool(String name, ObjectNode arguments, String token) throws Exception {
    return send(toolCall(name, arguments, token));
  }

  private static JsonNode result(MockHttpServletResponse response) throws Exception {
    assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(200);
    assertThat(response.getHeader("Cache-Control")).contains("no-store");
    assertThat(body(response).has("error")).as(response.getContentAsString()).isFalse();
    return body(response).path("result");
  }

  /** The data of a tool's answer, which is also its text. */
  private static JsonNode answer(MockHttpServletResponse response) throws Exception {
    JsonNode result = result(response);
    assertThat(result.path("isError").asBoolean()).isFalse();
    assertThat(JSON.readTree(result.path("content").get(0).path("text").asText()))
      .isEqualTo(result.path("structuredContent"));
    return result.path("structuredContent");
  }

  private JsonNode refused(MockHttpServletRequestBuilder request, int status, int code) throws Exception {
    var response = send(request);
    assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(status);
    assertThat(code(body(response))).isEqualTo(code);
    return body(response);
  }

  private int count(Owner owner, String action) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM security_events WHERE account_id = ? AND action = ?",
      Integer.class, owner.id(), action);
  }

  private int rows(Owner owner) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM agent_connections WHERE owner_id = ?", Integer.class, owner.id());
  }

  private String reason(Owner owner) {
    return jdbc.queryForObject("SELECT end_reason FROM agent_connections WHERE owner_id = ?", String.class, owner.id());
  }

  private int wrongAnswers(Owner owner) {
    return jdbc.queryForObject("SELECT agent_wrong_answers FROM users WHERE id = ?", Integer.class, owner.id());
  }

  /** A bearer sign-in of an owner with two-step sign-in on, up to and including the code. */
  private void bearerSignIn(Owner owner) throws Exception {
    var login = send(post(ApiPaths.AUTH_LOGIN).contentType("application/json")
      .content(json().put("email", owner.email()).put("password", PASSWORD).toString()));
    var done = send(post(ApiPaths.AUTH_LOGIN_SECOND_FACTOR).contentType("application/json").content(
      json().put("challenge", body(login).path("challenge").asText()).put("code", nextCode(owner)).toString()));
    assertThat(done.getStatus()).isEqualTo(200);
  }

  record Owner(UUID id, String email, String secret, String token, List<String> recovery) {
  }

  record Signed(String cookie, String csrf) {
  }

  private record BrowserStart(String bootCookie, String csrf, String challenge, JsonNode json) {
  }

  private JsonNode check(Signed browser, String purpose) throws Exception {
    var answer = send(control(post(ApiPaths.BROWSER_PASSKEY_CHECK)).header("Cookie", browser.cookie())
      .header(BrowserCsrfComponents.HEADER, browser.csrf()).content(json().put("purpose", purpose).toString()));
    assertThat(answer.getStatus()).isEqualTo(200);
    return body(answer).path("passkey");
  }

  private TestAuthenticator addPasskey(Owner owner, Signed browser) throws Exception {
    var authenticator = new TestAuthenticator(ORIGIN, "keynest.example");
    var options = send(browserPost(ApiPaths.ACCOUNT_PASSKEYS_OPTIONS, browser,
      json().put("password", PASSWORD).put("code", nextCode(owner))));
    var added = send(browserPost(ApiPaths.ACCOUNT_PASSKEYS, browser,
      json().put("name", "Key").put("credential", authenticator.register(body(options).path("options")))));
    assertThat(added.getStatus()).isEqualTo(200);
    return authenticator;
  }

  private MockHttpServletResponse changePassword(Signed browser, String current, String next) throws Exception {
    return send(control(post(ApiPaths.BROWSER_PASSWORD)).header("Cookie", browser.cookie())
      .header(BrowserCsrfComponents.HEADER, browser.csrf())
      .content(json().put("currentPassword", current).put("newPassword", next).toString()));
  }

  /** The next 30-second step's code: each step's code is accepted once. */
  private static String nextCode(Owner owner) {
    CLOCK.advance(30);
    return TotpCodes.at(owner.secret(), CLOCK.instant());
  }

  /** Six digits that no step near now accepts. */
  private static String wrongCode(Owner owner) {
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
  private static <T> List<T> together(Callable<T>... work) throws Exception {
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

  private Owner owner() {
    UUID id = UUID.randomUUID();
    String email = "agent-tools-" + id + "@example.invalid";
    jdbc.update("INSERT INTO users (id,email,password_hash,created_at,legacy_access_granted) VALUES (?,?,?,?,TRUE)", id,
      email, passwords.hash(PasswordHashingService.Work.startup(), PASSWORD), Instant.now().atOffset(ZoneOffset.UTC));
    return new Owner(id, email, null, null, List.of());
  }

  /** An owner with two-step sign-in on and a bearer session that stayed. */
  private Owner enabledOwner() throws Exception {
    return enable(owner());
  }

  private Owner enable(Owner owner) throws Exception {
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

  private Signed browserSignIn(Owner owner) throws Exception {
    var signedIn = send(browserFinish(browserPassword(owner.email()), "code", nextCode(owner)));
    assertThat(signedIn.getStatus()).isEqualTo(200);
    return signed(signedIn);
  }

  private Signed browserSignInPasswordOnly(String email) throws Exception {
    var boot = send(control(post(ApiPaths.BROWSER_BOOTSTRAP)).content("{}"));
    var login = send(control(post(ApiPaths.BROWSER_LOGIN))
      .header("Cookie",
        BrowserCredentialParser.BOOTSTRAP_COOKIE + "=" + cookie(boot, BrowserCredentialParser.BOOTSTRAP_COOKIE))
      .header(BrowserCsrfComponents.HEADER, body(boot).path("csrf").asText())
      .content(json().put("email", email).put("password", PASSWORD).toString()));
    assertThat(login.getStatus()).isEqualTo(200);
    return signed(login);
  }

  private static Signed signed(MockHttpServletResponse signedIn) throws Exception {
    return new Signed(
      BrowserCredentialParser.SESSION_COOKIE + "=" + cookie(signedIn, BrowserCredentialParser.SESSION_COOKIE),
      body(signedIn).path("csrf").asText());
  }

  private BrowserStart browserPassword(String email) throws Exception {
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

  private static MockHttpServletRequestBuilder browserFinish(BrowserStart start, String field, String value) {
    return control(post(ApiPaths.BROWSER_LOGIN_SECOND_FACTOR)).header("Cookie", start.bootCookie())
      .header(BrowserCsrfComponents.HEADER, start.csrf())
      .content(json().put("challenge", start.challenge()).put(field, value).toString());
  }

  private static MockHttpServletRequestBuilder browserPost(String path, Signed session, ObjectNode content) {
    return post(path).contentType("application/json").header("Origin", ORIGIN).header("Cookie", session.cookie())
      .header(BrowserCsrfComponents.HEADER, session.csrf()).content(content.toString());
  }

  private static MockHttpServletRequestBuilder browserGet(String path, Signed session) {
    return get(path).header("Cookie", session.cookie()).header(BrowserCsrfComponents.HEADER, session.csrf());
  }

  private static MockHttpServletRequestBuilder control(MockHttpServletRequestBuilder request) {
    return request.header("Origin", ORIGIN).header("X-Keynest-Browser", "1").contentType("application/json");
  }

  private static ObjectNode json() {
    return JSON.createObjectNode();
  }

  private long events(Owner owner, String action, String outcome) throws InterruptedException {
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

  private static String error(MockHttpServletResponse response) throws Exception {
    return body(response).path("error").asText();
  }

  private static String cookie(MockHttpServletResponse response, String name) {
    for (String header : response.getHeaders("Set-Cookie")) {
      Matcher match = COOKIE.matcher(header);
      if (match.find() && match.group(1).equals(name) && !match.group(2).isEmpty())
        return match.group(2);
    }
    return null;
  }
}
