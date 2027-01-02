package dev.keynest.manager.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.keynest.manager.http.ApiPaths;
import dev.keynest.manager.policy.StatedRules;
import dev.keynest.manager.security.SecurityEventStore;
import dev.keynest.manager.testing.TestAccounts;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import dev.keynest.manager.auth.secondfactor.TotpCodes;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.logging.LogLevel;
import org.springframework.boot.logging.LoggingSystem;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;

/**
 * ADR-0033 §5, T11: known canary values (the account password, a Vault password, a bearer, an authenticator key,
 * recovery codes, a backup passphrase, a run token, a generated password and a password hash) go through the real HTTP stack with
 * Keynest, Spring Security and Spring web logging at TRACE (with the operator override the startup guard requires),
 * and none of them may appear in the log output, in a stored security event or in an error body. A failure names only
 * which canary leaked and where, never its value. Two variants: {@link SecretCanaryOperatorDebugTest} as an operator
 * would turn it on, and {@link SecretCanaryWorstCaseTest}, which also forces the body-logging loggers that
 * {@code application.properties} keeps at INFO, so every redaction is exercised.
 */
@ExtendWith(OutputCaptureExtension.class)
@DirtiesContext
@org.springframework.context.annotation.Import(SecretCanaryLoggingHttpContract.CanaryAi.class)
abstract class SecretCanaryLoggingHttpContract {
  /** Every logger the variants raise; logging is shared by the whole test JVM, so later contexts must not inherit it. */
  private static final List<String> RAISED = List.of("dev.keynest", "org.springframework.security",
    "org.springframework.web", "org.springframework.http", "org.springframework.web.servlet.mvc.method.annotation",
    "org.springframework.web.method");
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String UNAMBIGUOUS = "ABCDEFGHJKMNPQRSTUVWXYZabcdefghjkmnpqrstuvwxyz23456789";
  private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
  private final List<String> errorBodies = new ArrayList<>();

  @LocalServerPort
  int port;
  @Autowired
  TestAccounts accounts;
  @Autowired
  JdbcTemplate jdbc;
  @Autowired
  SecurityEventStore securityEvents;
  @Autowired
  dev.keynest.manager.ai.AdapterLoopbackProvider canaryOwnServerProvider;
  @Autowired
  org.springframework.context.ApplicationContext context;

  /** ADR-0039 §5: a provider that answers rules, so the pasted text and the suggested rules join the canaries. */
  @org.springframework.boot.test.context.TestConfiguration
  static class CanaryAi {
    @org.springframework.context.annotation.Bean
    dev.keynest.manager.ai.AiProvider canaryAiProvider() {
      return new dev.keynest.manager.ai.AiProvider() {
        @Override
        public String id() {
          return "canary";
        }

        @Override
        public String name() {
          return "Canary";
        }

        @Override
        public boolean configured() {
          return true;
        }

        @Override
        public String explain(dev.keynest.manager.ai.PolicyFacts facts,
          dev.keynest.manager.ai.ProviderCredential credential) {
          return "Explanation.";
        }

        @Override
        public dev.keynest.manager.policy.StatedRules suggestRules(String ruleText,
          dev.keynest.manager.ai.ProviderCredential credential) {
          return new dev.keynest.manager.policy.StatedRules(true, 23, 97,
            dev.keynest.manager.policy.StatedRules.Use.NOT_ALLOWED, dev.keynest.manager.policy.StatedRules.Use.ALLOWED,
            dev.keynest.manager.policy.StatedRules.Use.REQUIRED, dev.keynest.manager.policy.StatedRules.Use.NOT_ALLOWED,
            false, false, dev.keynest.manager.policy.StatedRules.Symbols.ANY, null, null,
            dev.keynest.manager.policy.StatedRules.Spaces.NOT_MENTIONED, null);
        }

        @Override
        public dev.keynest.manager.policy.StatedRules readRulesError(String error,
          dev.keynest.manager.ai.ProviderCredential credential) {
          return suggestRules(error, credential);
        }

        @Override
        public dev.keynest.manager.ai.BreachFields readBreachNotice(String cleaned,
          dev.keynest.manager.ai.ProviderCredential credential) {
          var not = dev.keynest.manager.ai.BreachFields.Said.NOT_SAID;
          return new dev.keynest.manager.ai.BreachFields(true, java.util.List.of("Canary Company"), java.util.List.of(),
            2026, 3, null, new dev.keynest.manager.ai.BreachFields.Exposed(not, not, not, not));
        }
        @Override
        public KeyCheck check(dev.keynest.manager.ai.ProviderCredential credential) {
          return KeyCheck.ACCEPTED;
        }
      };
    }

    /** ADR-0040 §5: the real Gemini adapter, against a loopback Gemini, so its path joins the canaries. */
    @org.springframework.context.annotation.Bean
    dev.keynest.manager.ai.GeminiLoopbackProvider canaryGeminiProvider() throws java.io.IOException {
      return new dev.keynest.manager.ai.GeminiLoopbackProvider();
    }

    /** ADR-0042 §6: the real Anthropic adapter, against a loopback Anthropic. */
    @org.springframework.context.annotation.Bean
    dev.keynest.manager.ai.AnthropicLoopbackProvider canaryAnthropicProvider() throws java.io.IOException {
      return new dev.keynest.manager.ai.AnthropicLoopbackProvider();
    }

    /** ADR-0042 §6: the two adapters that several providers share. */
    @org.springframework.context.annotation.Bean
    dev.keynest.manager.ai.AdapterLoopbackProvider canaryResponsesProvider() throws java.io.IOException {
      return dev.keynest.manager.ai.AdapterLoopbackProvider.responses();
    }

    @org.springframework.context.annotation.Bean
    dev.keynest.manager.ai.AdapterLoopbackProvider canaryChatProvider() throws java.io.IOException {
      return dev.keynest.manager.ai.AdapterLoopbackProvider.chat();
    }

    @org.springframework.context.annotation.Bean
    dev.keynest.manager.ai.AdapterLoopbackProvider canaryOwnServerProvider() throws java.io.IOException {
      return dev.keynest.manager.ai.AdapterLoopbackProvider.ownServerCanary();
    }
  }

  @Test
  void noCanaryReachesTheLogsSecurityEventsOrErrorBodies(CapturedOutput output) throws Exception {
    String master = canary("Master");
    String vaultPassword = canary("Pass");
    String backup = canary("Backup") + " long backup phrase";
    String email = "canary-" + UUID.randomUUID() + "@example.invalid";
    accounts.register(email, master);

    var login = send("POST", ApiPaths.AUTH_LOGIN, null,
      JSON.createObjectNode().put("email", email).put("password", master).toString());
    assertThat(login.statusCode()).isEqualTo(200);
    String bearer = JSON.readTree(login.body()).path("token").asText();
    assertThat(bearer).isNotBlank();

    var created = send("POST", ApiPaths.VAULT_ITEMS, bearer,
      JSON.createObjectNode().put("label", "Canary item").put("password", vaultPassword).toString());
    assertThat(created.statusCode()).as("create").isEqualTo(200);
    String id = JSON.readTree(created.body()).path("id").asText();
    var revealed = send("POST", ApiPaths.VAULT_ITEMS + "/" + id + "/reveal", bearer, "{}");
    assertThat(revealed.statusCode()).as("reveal").isEqualTo(200);
    assertThat(revealed.body()).contains(vaultPassword);

    var setup = send("POST", ApiPaths.ACCOUNT_SECOND_FACTOR_SETUP, bearer,
      JSON.createObjectNode().put("password", master).toString());
    assertThat(setup.statusCode()).as("two-step setup").isEqualTo(200);
    String authenticatorKey = JSON.readTree(setup.body()).path("secret").asText();
    assertThat(authenticatorKey).matches("[A-Z2-7]{32}");
    var confirmed = send("POST", ApiPaths.ACCOUNT_SECOND_FACTOR_CONFIRM, bearer,
      "{\"code\":\"" + TotpCodes.at(authenticatorKey, Instant.now()) + "\"}");
    assertThat(confirmed.statusCode()).as("two-step confirm").isEqualTo(200);
    var recoveryCodes = new ArrayList<String>();
    JSON.readTree(confirmed.body()).path("recoveryCodes").forEach(code -> recoveryCodes.add(code.asText()));
    assertThat(recoveryCodes).isNotEmpty();

    String candidate = canary("Tool");
    assertThat(
      send("POST", ApiPaths.TOOLS_VALIDATE, null, JSON.createObjectNode().put("password", candidate).toString())
        .statusCode())
      .as("validate").isEqualTo(200);
    var generated = send("POST", ApiPaths.TOOLS_GENERATE, null, "");
    assertThat(generated.statusCode()).as("generate").isEqualTo(200);
    String generatedPassword = JSON.readTree(generated.body()).path("password").asText();
    var hashed = send("POST", ApiPaths.TOOLS_HASH_PASSWORD, null,
      JSON.createObjectNode().put("password", candidate).toString());
    assertThat(hashed.statusCode()).as("hash").isEqualTo(200);
    String hash = JSON.readTree(hashed.body()).path("hash").asText();
    assertThat(hash).startsWith("$argon2id$");

    String all = "{\"destination\":\"keynest\",\"scope\":\"all\"}";
    var preview = send("POST", ApiPaths.VAULT_EXPORT_PREVIEW, bearer, all);
    assertThat(preview.statusCode()).as("export preview").isEqualTo(200);
    String snapshot = JSON.readTree(preview.body()).path("snapshot").asText();
    var download = send("POST", ApiPaths.VAULT_EXPORT_DOWNLOAD, bearer,
      JSON.createObjectNode().put("destination", "keynest").put("scope", "all").put("snapshot", snapshot)
        .put("accountPassword", master).put("backupPassphrase", backup).toString());
    assertThat(download.statusCode()).as("export download").isEqualTo(200);

    // ADR-0039: the pasted rule text and the rules suggested from it, and an impact preview.
    String pasted = "Use " + canary("Paste") + " as a guide: 23 to 97 characters, with a digit.";
    var suggested = send("POST", ApiPaths.AI_RULES_SUGGEST, bearer,
      JSON.createObjectNode().put("providerId", "canary").put("text", pasted).toString(), "X-Keynest-AI-Key",
      "synthetic-canary-provider-key");
    assertThat(suggested.statusCode()).as("rules suggestion").isEqualTo(200);
    String rules = JSON.readTree(suggested.body()).path("rules").asText();
    assertThat(rules).contains("minlength: 23");
    // ADR-0040: the same through the real Gemini adapter, and a refused upstream answer that echoes the key and text.
    var viaGemini = send(
      "POST", ApiPaths.AI_RULES_SUGGEST, bearer, JSON.createObjectNode()
        .put("providerId", dev.keynest.manager.ai.GeminiLoopbackProvider.ID).put("text", pasted).toString(),
      "X-Keynest-AI-Key", "synthetic-canary-provider-key");
    assertThat(viaGemini.statusCode()).as("rules suggestion through Gemini").isEqualTo(200);
    String geminiRules = JSON.readTree(viaGemini.body()).path("rules").asText();
    assertThat(geminiRules).contains("minlength: 24");
    var refusedGemini = send("POST", ApiPaths.AI_RULES_SUGGEST, bearer,
      JSON.createObjectNode().put("providerId", dev.keynest.manager.ai.GeminiLoopbackProvider.ID)
        .put("text", pasted + " " + dev.keynest.manager.ai.GeminiLoopbackProvider.FAIL).toString(),
      "X-Keynest-AI-Key", "synthetic-canary-provider-key");
    assertThat(refusedGemini.statusCode()).as("refused Gemini answer").isEqualTo(502);
    errorBodies.add(refusedGemini.body());
    // ADR-0042: and through the real Anthropic adapter. These are this account's fourth and fifth AI requests, the most
    // one account may make in a minute.
    var viaAnthropic = send(
      "POST", ApiPaths.AI_RULES_SUGGEST, bearer, JSON.createObjectNode()
        .put("providerId", dev.keynest.manager.ai.AnthropicLoopbackProvider.ID).put("text", pasted).toString(),
      "X-Keynest-AI-Key", "synthetic-canary-provider-key");
    assertThat(viaAnthropic.statusCode()).as("rules suggestion through Anthropic").isEqualTo(200);
    String anthropicRules = JSON.readTree(viaAnthropic.body()).path("rules").asText();
    assertThat(anthropicRules).contains("minlength: 25");
    var refusedAnthropic = send("POST", ApiPaths.AI_RULES_SUGGEST, bearer,
      JSON.createObjectNode().put("providerId", dev.keynest.manager.ai.AnthropicLoopbackProvider.ID)
        .put("text", pasted + " " + dev.keynest.manager.ai.AnthropicLoopbackProvider.FAIL).toString(),
      "X-Keynest-AI-Key", "synthetic-canary-provider-key");
    assertThat(refusedAnthropic.statusCode()).as("refused Anthropic answer").isEqualTo(502);
    assertThat(refusedAnthropic.body()).contains("AI_UNAVAILABLE");
    errorBodies.add(refusedAnthropic.body());
    // The shared adapters, from a second account, because one account may make five AI requests in a minute.
    String second = canary("Second");
    String secondBearer = accounts.register("canary-" + UUID.randomUUID() + "@example.invalid", second).token();
    var sharedRules = new ArrayList<String>();
    String third = canary("Third");
    String thirdBearer = accounts.register("canary-" + UUID.randomUUID() + "@example.invalid", third).token();
    for (String provider : List.of("canary-responses", "canary-chat", "canary-own")) {
      String sharedBearer = "canary-own".equals(provider) ? thirdBearer : secondBearer;
      var good = send("POST", ApiPaths.AI_RULES_SUGGEST, sharedBearer,
        JSON.createObjectNode().put("providerId", provider).put("text", pasted).toString(), "X-Keynest-AI-Key",
        "synthetic-canary-provider-key");
      assertThat(good.statusCode()).as("rules suggestion through " + provider).isEqualTo(200);
      sharedRules.add(JSON.readTree(good.body()).path("rules").asText());
      assertThat(sharedRules.getLast()).contains("minlength: 26");
      var refused = send("POST", ApiPaths.AI_RULES_SUGGEST, sharedBearer,
        JSON.createObjectNode().put("providerId", provider)
          .put("text", pasted + " " + dev.keynest.manager.ai.AdapterLoopbackProvider.FAIL).toString(),
        "X-Keynest-AI-Key", "synthetic-canary-provider-key");
      assertThat(refused.statusCode()).as("refused answer through " + provider).isEqualTo(502);
      assertThat(refused.body()).contains("AI_UNAVAILABLE");
      errorBodies.add(refused.body());
    }
    assertThat(send("POST", ApiPaths.ACCOUNT_PASSWORD_POLICY_PREVIEW, bearer, "{\"mode\":\"default\"}").statusCode())
      .as("impact preview").isEqualTo(200);

    // ADR-0045: a pasted breach email, what is left of it, the names read from it and the search for them. Another
    // account again, for its own five AI requests.
    String reader = "canary-" + UUID.randomUUID() + "@example.invalid";
    accounts.register(reader, master);
    String readerBearer = JSON.readTree(send("POST", ApiPaths.AUTH_LOGIN, null,
      JSON.createObjectNode().put("email", reader).put("password", master).toString()).body()).path("token").asText();
    String notice = canary("Notice");
    String pastedNotice = notice + " told " + reader + " that Canary Company was breached in March 2026.";
    var cleanedNotice = send("POST", ApiPaths.AI_BREACH_CLEAN, readerBearer,
      JSON.createObjectNode().put("text", pastedNotice).toString());
    assertThat(cleanedNotice.statusCode()).as("breach email cleaned").isEqualTo(200);
    String left = JSON.readTree(cleanedNotice.body()).path("text").asText();
    assertThat(left).contains("Canary Company").doesNotContain(reader);
    var readNotice = send("POST", ApiPaths.AI_BREACH_READ, readerBearer,
      JSON.createObjectNode().put("providerId", "canary").put("text", left).toString(), "X-Keynest-AI-Key",
      "synthetic-canary-provider-key");
    assertThat(readNotice.statusCode()).as("breach email read").isEqualTo(200);
    assertThat(readNotice.body()).contains("Canary Company");
    var refusedNotice = send("POST", ApiPaths.AI_BREACH_READ, readerBearer,
      JSON.createObjectNode().put("providerId", dev.keynest.manager.ai.GeminiLoopbackProvider.ID)
        .put("text", left + " " + dev.keynest.manager.ai.GeminiLoopbackProvider.FAIL).toString(),
      "X-Keynest-AI-Key", "synthetic-canary-provider-key");
    assertThat(refusedNotice.statusCode()).as("refused Gemini answer about a breach email").isEqualTo(502);
    errorBodies.add(refusedNotice.body());
    String searchedCompany = canary("Firm");
    assertThat(send("POST", ApiPaths.VAULT_BREACH_CHECK, readerBearer,
      "{\"sites\":[],\"companies\":[\"" + searchedCompany + "\"],\"lastDay\":null}").statusCode()).as("breach check")
      .isEqualTo(200);
    // ADR-0046 §4: a website's pasted error, what was read from it, a refused answer and a refused text.
    String siteError = canary("SiteError");
    var readError = send("POST", ApiPaths.AI_RULES_READ_ERROR, readerBearer,
      JSON.createObjectNode().put("providerId", "canary").put("text", siteError).toString(), "X-Keynest-AI-Key",
      "synthetic-canary-provider-key");
    assertThat(readError.statusCode()).as("website error read").isEqualTo(200);
    String errorRules = JSON.readTree(readError.body()).path("rules").asText();
    assertThat(errorRules).contains("maxlength: 97");
    var refusedError = send("POST", ApiPaths.AI_RULES_READ_ERROR, readerBearer,
      JSON.createObjectNode().put("providerId", dev.keynest.manager.ai.GeminiLoopbackProvider.ID)
        .put("text", siteError + " " + dev.keynest.manager.ai.GeminiLoopbackProvider.FAIL).toString(),
      "X-Keynest-AI-Key", "synthetic-canary-provider-key");
    assertThat(refusedError.statusCode()).as("refused Gemini answer about a website error").isEqualTo(502);
    errorBodies.add(refusedError.body());
    error(send("POST", ApiPaths.AI_RULES_READ_ERROR, readerBearer,
      JSON.createObjectNode().put("providerId", "canary").put("text", siteError + " " + reader).toString(),
      "X-Keynest-AI-Key", "synthetic-canary-provider-key"));
    error(send("POST", ApiPaths.AI_RULES_READ_ERROR, readerBearer,
      JSON.createObjectNode().put("providerId", "canary").put("text", "x").put("password", siteError).toString(),
      "X-Keynest-AI-Key", "synthetic-canary-provider-key"));
    // ADR-0046 §3: an item's own rules corrected, and bodies that can't be read or used.
    assertThat(send("POST", ApiPaths.VAULT_ITEM_RULES_CORRECT, bearer,
      "{\"itemRules\":\"minlength: 9; maxlength: 93;\",\"stated\":{\"maxLength\":91}}").statusCode()).as("correction")
      .isEqualTo(200);
    error(send("POST", ApiPaths.VAULT_ITEM_RULES_CORRECT, bearer, JSON.createObjectNode()
      .put("itemRules", vaultPassword).set("stated", JSON.createObjectNode().put("maxLength", 9)).toString()));
    error(send("POST", ApiPaths.VAULT_ITEM_RULES_CORRECT, bearer,
      "{\"stated\":{\"symbolsList\":[\"" + vaultPassword + "\"]}}"));
    // ADR-0043 §6: a run token, its name and its variable, in a use, in the list and in refusals.
    String tokenName = canary("Token");
    String variable = "CANARY_VARIABLE_"
      + UUID.randomUUID().toString().replace("-", "").toUpperCase(java.util.Locale.ROOT);
    UUID owner = jdbc.queryForObject("SELECT id FROM users WHERE email = ?", UUID.class, email);
    String runToken = dev.keynest.manager.runtoken.RunTokenTestAccess
      .issue(context, owner, tokenName, variable, UUID.fromString(id)).token();
    var used = send("POST", ApiPaths.RUN_SECRETS, runToken, "");
    assertThat(used.statusCode()).as("run").isEqualTo(200);
    assertThat(used.body()).contains(vaultPassword, tokenName, variable);
    assertThat(send("GET", ApiPaths.ACCOUNT_RUN_TOKENS, bearer, "").body()).contains(tokenName, variable);
    error(send("POST", ApiPaths.RUN_SECRETS, runToken, "{\"password\":\"" + vaultPassword + "\"}"));
    error(send("POST", ApiPaths.RUN_SECRETS, runToken + "x", ""));
    error(send("GET", ApiPaths.VAULT_ITEMS, runToken, ""));
    String missing = dev.keynest.manager.runtoken.RunTokenTestAccess
      .issue(context, owner, tokenName, variable, UUID.randomUUID()).token();
    // This refusal names the variable, which its owner chose, in the answer only.
    assertThat(send("POST", ApiPaths.RUN_SECRETS, missing, "").body()).contains("RUN_SECRET_UNAVAILABLE", variable);

    // Refused and malformed requests that carry the canaries: the answers must not echo them.
    error(send("POST", ApiPaths.AI_BREACH_CLEAN, readerBearer, "{\"text\":[\"" + notice + "\"]}"));
    error(send("POST", ApiPaths.AI_BREACH_READ, readerBearer,
      JSON.createObjectNode().put("providerId", notice).put("text", left).toString(), "X-Keynest-AI-Key",
      "synthetic-canary-provider-key"));
    error(send("POST", ApiPaths.VAULT_BREACH_CHECK, readerBearer,
      "{\"sites\":[\"" + searchedCompany + "\"],\"companies\":[],\"lastDay\":\"" + notice + "\"}"));
    error(send("POST", ApiPaths.AUTH_LOGIN, null, "{\"email\":\"" + email + "\",\"password\":\"" + master));
    error(send("POST", ApiPaths.AUTH_LOGIN, null, "{\"email\":\"" + email + "\",\"password\":[\"" + master + "\"]}"));
    error(send("POST", ApiPaths.AUTH_LOGIN, null,
      JSON.createObjectNode().put("email", email).put("password", vaultPassword).toString()));
    error(send("POST", ApiPaths.VAULT_ITEMS, bearer,
      "{\"label\":\"Canary\",\"password\":\"" + vaultPassword + "\",\"unknown\":\"" + backup + "\"}"));
    error(send("POST", ApiPaths.VAULT_ITEMS, bearer + "x",
      JSON.createObjectNode().put("password", vaultPassword).toString()));
    error(send("POST", ApiPaths.ACCOUNT_SECOND_FACTOR_SETUP, bearer, "{\"password\":\"" + authenticatorKey + "\"}"));
    error(send("POST", ApiPaths.VAULT_EXPORT_DOWNLOAD, bearer,
      JSON.createObjectNode().put("destination", "keynest").put("scope", "all").put("snapshot", snapshot)
        .put("accountPassword", backup).put("backupPassphrase", master).toString()));

    var canaries = new java.util.LinkedHashMap<String, String>(Map.of("account password", master, "Vault password",
      vaultPassword, "backup passphrase", backup, "bearer", bearer, "authenticator key", authenticatorKey,
      "checked password", candidate, "generated password", generatedPassword, "password hash", hash));
    canaries.put("pasted rule text", pasted);
    canaries.put("suggested rules", rules);
    canaries.put("rules suggested through Gemini", geminiRules);
    canaries.put("rules suggested through Anthropic", anthropicRules);
    canaries.put("breach email", notice);
    canaries.put("website error", siteError);
    canaries.put("rules read from a website error", errorRules);
    canaries.put("company searched for", searchedCompany);
    canaries.put("run token", runToken);
    canaries.put("second run token", missing);
    canaries.put("run token name", tokenName);
    canaries.put("run token variable", variable);
    canaries.put("rules suggested through a shared adapter", sharedRules.getFirst());
    canaries.put("second account password", second);
    canaries.put("second bearer", secondBearer);
    canaries.put("third account password", third);
    canaries.put("third bearer", thirdBearer);
    canaries.put("own server's name", dev.keynest.manager.ai.AdapterLoopbackProvider.OWN_HOST);
    canaries.put("own server's address", canaryOwnServerProvider.address());
    canaries.put("AI key", "synthetic-canary-provider-key");
    for (int i = 0; i < recoveryCodes.size(); i++)
      canaries.put("recovery code " + (i + 1), recoveryCodes.get(i));
    // Events are written by a background batch about once a second; write what is queued now before reading.
    securityEvents.flush();
    String events = String.join("\n",
      jdbc.queryForList("SELECT * FROM security_events").stream().map(Object::toString).toList());
    assertThat(events).as("security events were recorded").isNotBlank();
    String logs = output.getAll();
    assertThat(logs).as("TRACE logging ran").contains("TRACE");
    var leaks = new ArrayList<String>();
    for (var canary : canaries.entrySet()) {
      for (String line : logs.split("\\R"))
        if (line.contains(canary.getValue()))
          leaks.add("the " + canary.getKey() + " in a log line from " + loggerOf(line));
      if (events.contains(canary.getValue()))
        leaks.add("the " + canary.getKey() + " in a security event");
      for (String body : errorBodies)
        if (body.contains(canary.getValue()))
          leaks.add("the " + canary.getKey() + " in an error body");
    }
    assertThat(leaks).as("canaries found (names and places only, never values)").isEmpty();
  }

  /** The logger column of a Spring Boot console line, so a failure says where a value leaked without printing it. */
  private static String loggerOf(String line) {
    int colon = line.indexOf(" : ");
    int bracket = line.lastIndexOf("] ", colon < 0 ? line.length() : colon);
    return colon > 0 && bracket > 0 ? line.substring(bracket + 2, colon).trim() : "an unformatted line";
  }

  @AfterAll
  static void restoreTheSharedLogLevels() {
    var logging = LoggingSystem.get(SecretCanaryLoggingHttpContract.class.getClassLoader());
    for (String name : RAISED)
      logging.setLogLevel(name, null);
    // application.properties keeps these two at INFO; restore that for any context still cached in this JVM.
    logging.setLogLevel("org.springframework.web.servlet.mvc.method.annotation", LogLevel.INFO);
    logging.setLogLevel("org.springframework.web.method", LogLevel.INFO);
  }

  private void error(HttpResponse<String> response) {
    assertThat(response.statusCode()).as("a refused request").isBetween(400, 499);
    errorBodies.add(response.body());
  }

  private HttpResponse<String> send(String method, String path, String bearer, String body) throws Exception {
    return send(method, path, bearer, body, null, null);
  }

  private HttpResponse<String> send(String method, String path, String bearer, String body, String header, String value)
    throws Exception {
    var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(20))
      .header("Content-Type", "application/json").method(method, HttpRequest.BodyPublishers.ofString(body));
    if (bearer != null)
      request.header("Authorization", "Bearer " + bearer);
    if (header != null)
      request.header(header, value);
    return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
  }

  /** A random value no fixture, message or default could contain, in the shape the password rules accept. */
  private static String canary(String kind) {
    var random = new java.security.SecureRandom();
    var value = new StringBuilder("Canary").append(kind).append('-');
    char previous = 0;
    while (value.length() < kind.length() + 31) {
      char next = UNAMBIGUOUS.charAt(random.nextInt(UNAMBIGUOUS.length()));
      if (next != previous)
        value.append(next);
      previous = next;
    }
    return value.append("-Qz7!").toString();
  }
}
