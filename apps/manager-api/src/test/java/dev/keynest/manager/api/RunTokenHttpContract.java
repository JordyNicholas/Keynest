package dev.keynest.manager.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.keynest.manager.http.ApiPaths;
import dev.keynest.manager.runtoken.RunTokenTestAccess;
import dev.keynest.manager.runtoken.RunTokens;
import dev.keynest.manager.vault.export.EncryptedVaultBackup;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpMethod;

/**
 * ADR-0043 build step 1 over HTTP, on H2 and PostgreSQL: making a run token only with a fresh password and, with two-step
 * sign-in on, a code or passkey; what it returns; where it is refused; and everything that ends it.
 */
@SpringBootTest(properties = {"keynest.rate-limit.enabled=false", "keynest.second-factor.setup-enabled=true",
  "keynest.login-throttle.failure-limit=50", "keynest.browser-session.enabled=true",
  "keynest.browser-session.origin=https://keynest.example", "keynest.browser-session.lifetime=7d",
  "keynest.browser-session.idle-timeout=8h", "keynest.run-tokens.enabled=true", "keynest.ai.enabled=true",
  "keynest.ai.saved-keys-enabled=true", "keynest.agent-tools.enabled=true", "keynest.agent-runs.enabled=true",
  "keynest.agent-runs.unreviewed=made-up-logins-only"})
@AutoConfigureMockMvc
abstract class RunTokenHttpContract extends RunTokenHttpSupport {
  private static final String OTHER = "mN7&pQ8*rS9!tU2@vW3#";
  private static final String NEXT_PASSWORD = "Another synthetic passphrase!43";
  @Autowired
  RouteAccessCatalog catalog;
  @Autowired
  RunTokens tokens;
  @Autowired
  dev.keynest.manager.auth.LoginAttemptLimiter attempts;

  // ---- making, using, seeing and revoking ----------------------------------------------------------------------------

  @Test
  void aTokenReturnsExactlyItsItemsAndEveryUseIsCountedAndRecorded() throws Exception {
    Owner owner = owner();
    Signed browser = browserSignInPasswordOnly(owner.email());
    assertThat(tokens(browser).path("available").asBoolean()).isTrue();
    assertThat(tokens(browser).path("secondFactor").asBoolean()).isFalse();
    assertThat(tokens(browser).path("tokens")).isEmpty();
    UUID login = item(browser, "Database", SECRET, null);
    UUID api = item(browser, "Stripe", "sk_synthetic_0123456789", "api-token");
    UUID phrase = item(browser, "Backups", "Synthetic backup phrase nobody uses!7", "backup-passphrase");
    item(browser, "Not in the token", OTHER, null);

    var answer = make(browser, wanted("DATABASE_PASSWORD", login, "STRIPE_LIVE_KEY", api, "BACKUP_PASSPHRASE", phrase));
    assertThat(answer.getStatus()).as(answer.getContentAsString()).isEqualTo(200);
    assertThat(answer.getHeader("Cache-Control")).contains("no-store");
    String token = body(answer).path("token").asText();
    assertThat(token).matches("keynest_run_[A-Za-z0-9_-]{43}");
    JsonNode details = body(answer).path("details");
    assertThat(details.path("expiresAt").asText()).isEqualTo(
      CLOCK.instant().truncatedTo(java.time.temporal.ChronoUnit.SECONDS).plus(Duration.ofDays(30)).toString());
    UUID id = UUID.fromString(details.path("id").asText());
    // Nothing stored holds the token, its name, a variable or an item in the clear.
    byte[] sealed = jdbc.queryForObject("SELECT sealed_details FROM run_tokens WHERE token_id = ?", byte[].class, id);
    assertThat(new String(sealed, java.nio.charset.StandardCharsets.ISO_8859_1)).doesNotContain("Website", "STRIPE",
      login.toString());

    var used = run(token);
    assertThat(used.getStatus()).as(used.getContentAsString()).isEqualTo(200);
    assertThat(used.getHeader("Cache-Control")).contains("no-store");
    JsonNode body = body(used);
    assertThat(body.path("token").path("name").asText()).isEqualTo("Website deploy");
    assertThat(body.path("token").path("expiresAt").asText()).isEqualTo(details.path("expiresAt").asText());
    assertThat(body.path("secrets").findValuesAsText("name")).containsExactly("DATABASE_PASSWORD", "STRIPE_LIVE_KEY",
      "BACKUP_PASSPHRASE");
    assertThat(body.path("secrets").findValuesAsText("value")).containsExactly(SECRET, "sk_synthetic_0123456789",
      "Synthetic backup phrase nobody uses!7");
    assertThat(body).hasSize(2);

    // The new value after a rotation, from the same token.
    assertThat(send(put(ApiPaths.vaultItem(login.toString())).contentType("application/json").header("Origin", ORIGIN)
      .header("Cookie", browser.cookie()).header(BrowserCsrfComponents.HEADER, browser.csrf())
      .content(json().put("label", "Database").put("password", OTHER).toString())).getStatus()).isEqualTo(200);
    assertThat(body(run(token)).path("secrets").get(0).path("value").asText()).isEqualTo(OTHER);

    JsonNode listed = tokens(browser).path("tokens").get(0);
    assertThat(listed.path("name").asText()).isEqualTo("Website deploy");
    assertThat(listed.path("readable").asBoolean()).isTrue();
    assertThat(listed.path("uses").asInt()).isEqualTo(2);
    assertThat(listed.path("lastUsedAt").isNull()).isFalse();
    assertThat(listed.path("variables").findValuesAsText("itemId")).containsExactly(login.toString(), api.toString(),
      phrase.toString());
    assertThat(tokens(browser).toString()).doesNotContain(token, token.substring(20), SECRET, OTHER);

    // One stored event for each step, with the token's ID, and never a second one from the request.
    assertThat(stored(owner, "RUN_TOKEN_CREATE")).containsExactly(id);
    assertThat(stored(owner, "RUN_TOKEN_USE")).containsExactly(id, id);
    var revoked = send(browserPost(revoke(id), browser, json()));
    assertThat(revoked.getStatus()).isEqualTo(200);
    assertThat(stored(owner, "RUN_TOKEN_REVOKE")).containsExactly(id);
    assertUnknown(token);
    assertThat(tokens(browser).path("tokens")).isEmpty();
    var again = send(browserPost(revoke(id), browser, json()));
    assertThat(again.getStatus()).isEqualTo(404);
    assertThat(error(again)).isEqualTo("RUN_TOKEN_MISSING");
    settle();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM security_events WHERE account_id = ? AND action LIKE "
      + "'RUN_TOKEN%' AND outcome = 'SUCCESS'", Integer.class, owner.id())).isEqualTo(4);
    // Recent activity shows what was made and ended, not each use.
    assertThat(send(browserGet(ApiPaths.ACCOUNT_ACTIVITY, browser)).getContentAsString())
      .contains("RUN_TOKEN_CREATE", "RUN_TOKEN_REVOKE").doesNotContain("RUN_TOKEN_USE");
  }

  /** The token IDs of the owner's successful events of one kind; those are stored in the step's own transaction. */
  private List<UUID> stored(Owner owner, String action) {
    return jdbc.queryForList("SELECT run_token_id FROM security_events WHERE account_id = ? AND action = ? "
      + "AND outcome = 'SUCCESS' AND http_status = 200", UUID.class, owner.id(), action);
  }

  /** Waits past the queue's one-second writes, so an event wrongly recorded twice would show. */
  private static void settle() throws InterruptedException {
    Thread.sleep(1500);
  }

  private void assertUnknown(String token) throws Exception {
    var answer = run(token);
    assertThat(answer.getStatus()).isEqualTo(401);
    assertThat(answer.getContentAsString()).isEqualTo("{\"error\":\"authentication_required\"}");
    assertThat(answer.getHeader("Cache-Control")).contains("no-store");
  }

  @Test
  void everyTokenThatDoesNotWorkGetsTheSameAnswer() throws Exception {
    Owner owner = owner();
    Signed browser = browserSignInPasswordOnly(owner.email());
    Made made = made(browser, wanted("A", item(browser, "A", SECRET, null)));
    var revoked = send(browserPost(revoke(made.id()), browser, json()));
    assertThat(revoked.getStatus()).isEqualTo(200);
    var gone = run(made.token());
    var unknown = run(RunTokens.PREFIX + "a".repeat(43));
    var malformed = run("keynest_run_short");
    for (var answer : List.of(unknown, malformed)) {
      assertThat(answer.getStatus()).isEqualTo(gone.getStatus()).isEqualTo(401);
      assertThat(answer.getContentAsString()).isEqualTo(gone.getContentAsString());
      assertThat(answer.getContentType()).isEqualTo(gone.getContentType());
      assertThat(answer.getHeaderNames()).containsExactlyInAnyOrderElementsOf(gone.getHeaderNames());
    }
  }

  // ---- the proof ---------------------------------------------------------------------------------------------------------

  @Test
  void makingOneNeedsThePasswordAndWithTwoStepOnACodeMadeForNothingElse() throws Exception {
    Owner owner = enabledOwner();
    Signed browser = browserSignIn(owner);
    UUID item = item(browser, "A", SECRET, null);
    assertThat(tokens(browser).path("secondFactor").asBoolean()).isTrue();
    assertThat(error(make(browser, wanted("A", item)))).isEqualTo("RUN_TOKEN_CODE_REQUIRED");
    assertThat(error(make(browser, wanted("A", item).put("password", "wrong").put("code", nextCode(owner)))))
      .isEqualTo("RUN_TOKEN_PASSWORD_INCORRECT");
    assertThat(error(make(browser, wanted("A", item).put("code", wrongCode(owner)))))
      .isEqualTo("RUN_TOKEN_CODE_INCORRECT");
    // A recovery code has no place in the request at all.
    assertThat(error(make(browser, wanted("A", item).put("recoveryCode", owner.recovery().get(0)))))
      .isEqualTo("RUN_TOKEN_INVALID_REQUEST");
    assertThat(wrongAnswers(owner)).isEqualTo(2);
    assertThat(rows(owner)).isZero();

    String code = nextCode(owner);
    made(browser, wanted("A", item).put("code", code));
    assertThat(wrongAnswers(owner)).as("a right code clears the count").isZero();
    // The proof was for that one token.
    assertThat(error(make(browser, wanted("A", item).put("code", code)))).isEqualTo("RUN_TOKEN_CODE_ALREADY_USED");
    assertThat(error(make(browser, wanted("A", item)))).isEqualTo("RUN_TOKEN_CODE_REQUIRED");
    assertThat(wrongAnswers(owner)).isZero();
    assertThat(rows(owner)).isEqualTo(1);

    // A bearer session, even with everything right, and a browser session without its CSRF value.
    var bearer = send(post(ApiPaths.ACCOUNT_RUN_TOKENS).contentType("application/json")
      .header("Authorization", "Bearer " + owner.token())
      .content(wanted("A", item).put("code", nextCode(owner)).toString()));
    assertThat(bearer.getStatus()).isEqualTo(403);
    assertThat(error(bearer)).isEqualTo("RUN_TOKEN_SESSION_REQUIRED");
    assertThat(send(post(ApiPaths.ACCOUNT_RUN_TOKENS).contentType("application/json").header("Origin", ORIGIN)
      .header("Cookie", browser.cookie()).content(wanted("A", item).put("code", nextCode(owner)).toString()))
      .getStatus()).isEqualTo(403);
    assertThat(rows(owner)).isEqualTo(1);
    // With two-step off, the password alone is the proof and a code has nothing to prove.
    Owner plain = owner();
    Signed plainBrowser = browserSignInPasswordOnly(plain.email());
    UUID plainItem = item(plainBrowser, "A", SECRET, null);
    assertThat(error(make(plainBrowser, wanted("A", plainItem).put("code", "123456"))))
      .isEqualTo("RUN_TOKEN_INVALID_REQUEST");
    assertThat(error(make(plainBrowser, wanted("A", plainItem).put("password", "wrong"))))
      .isEqualTo("RUN_TOKEN_PASSWORD_INCORRECT");
    made(plainBrowser, wanted("A", plainItem));
  }

  @Test
  void fiveWrongAnswersCloseThisAndTheSavedKeyConfirmationUntilASignInWithACode() throws Exception {
    Owner owner = enabledOwner();
    Signed browser = browserSignIn(owner);
    UUID item = item(browser, "A", SECRET, null);
    for (int i = 0; i < 2; i++)
      assertThat(error(make(browser, wanted("A", item).put("code", wrongCode(owner)))))
        .isEqualTo("RUN_TOKEN_CODE_INCORRECT");
    for (int i = 0; i < 2; i++)
      assertThat(error(confirmAiKey(browser, wrongCode(owner)))).isEqualTo("AI_KEY_CODE_INCORRECT");
    assertThat(error(make(browser, wanted("A", item).put("password", "wrong").put("code", nextCode(owner)))))
      .isEqualTo("RUN_TOKEN_PASSWORD_INCORRECT");
    // Closed for both, whatever is right now.
    assertThat(error(make(browser, wanted("A", item).put("code", nextCode(owner)))))
      .isEqualTo("RUN_TOKEN_CONFIRMATION_CLOSED");
    assertThat(error(confirmAiKey(browser, nextCode(owner)))).isEqualTo("AI_KEY_CONFIRMATION_CLOSED");
    assertThat(rows(owner)).isZero();
    Signed again = browserSignIn(owner);
    made(again, wanted("A", item).put("code", nextCode(owner)));
  }

  /** ADR-0033 §2: wrong passwords on any step of the session pause this one too, without counting as a wrong answer. */
  @Test
  void tooManyWrongPasswordsInTheSessionPauseMakingOne() throws Exception {
    Owner owner = enabledOwner();
    Signed browser = browserSignIn(owner);
    UUID item = item(browser, "A", SECRET, null);
    String digest = jdbc.queryForObject(
      "SELECT token_digest FROM auth_sessions WHERE user_id = ? AND transport_kind = 'BROWSER_COOKIE'", String.class,
      owner.id());
    // These tests raise the limit to 50.
    for (int i = 0; i < 50; i++)
      try (var attempt = attempts.beginSessionPassword(digest)) {
        attempt.failed();
      }
    var paused = make(browser, wanted("A", item).put("code", nextCode(owner)));
    assertThat(paused.getStatus()).isEqualTo(429);
    assertThat(error(paused)).isEqualTo("RATE_LIMITED");
    assertThat(Integer.parseInt(paused.getHeader("Retry-After"))).isBetween(1, 30);
    assertThat(paused.getHeader("Cache-Control")).contains("no-store");
    assertThat(wrongAnswers(owner)).isZero();
    assertThat(rows(owner)).isZero();
  }

  private org.springframework.mock.web.MockHttpServletResponse confirmAiKey(Signed browser, String code)
    throws Exception {
    return send(
      browserPost(ApiPaths.ACCOUNT_AI_KEYS_CONFIRM, browser, json().put("password", PASSWORD).put("code", code)));
  }

  private int wrongAnswers(Owner owner) {
    return jdbc.queryForObject("SELECT ai_key_wrong_answers FROM account_second_factor WHERE owner_id = ?",
      Integer.class, owner.id());
  }

  @Test
  void aPasskeyWorksOnlyWhenItsChallengeWasForARunTokenAndOnce() throws Exception {
    Owner owner = enabledOwner();
    Signed browser = browserSignIn(owner);
    UUID item = item(browser, "A", SECRET, null);
    var passkey = addPasskey(owner, browser);
    assertThat(error(make(browser, wanted("A", item).put("passkey", passkey.sign(check(browser, "unlock"))))))
      .isEqualTo("RUN_TOKEN_PASSKEY_INCORRECT");
    String answer = passkey.sign(check(browser, "run-token"));
    made(browser, wanted("A", item).put("passkey", answer));
    assertThat(error(make(browser, wanted("A", item).put("passkey", answer)))).isEqualTo("RUN_TOKEN_PASSKEY_INCORRECT");
    // With Passkey required on, a code isn't taken; and turning it on ended the token.
    assertThat(send(browserPost(ApiPaths.ACCOUNT_PASSKEYS_REQUIRED, browser,
      json().put("password", PASSWORD).put("required", true).put("passkey", passkey.sign(check(browser, "required")))))
      .getStatus()).isEqualTo(200);
    assertThat(rows(owner)).isZero();
    assertThat(stored(owner, "RUN_TOKEN_REVOKE")).hasSize(1);
    assertThat(error(make(browser, wanted("A", item).put("code", nextCode(owner)))))
      .isEqualTo("RUN_TOKEN_PASSKEY_REQUIRED");
    made(browser, wanted("A", item).put("passkey", passkey.sign(check(browser, "run-token"))));
  }

  // ---- what a token may cover ------------------------------------------------------------------------------------------

  @Test
  void onlyTheOwnersOwnItemsOfThreeKindsCanBePutIn() throws Exception {
    Owner owner = owner();
    Signed browser = browserSignInPasswordOnly(owner.email());
    Owner other = owner();
    Signed otherBrowser = browserSignInPasswordOnly(other.email());
    UUID mine = item(browser, "Mine", SECRET, null);
    UUID theirs = item(otherBrowser, "Theirs", SECRET, null);
    UUID authenticator = item(browser, "Key", "JBSWY3DPEHPK3PXP", "authenticator-key");
    UUID codes = item(browser, "Codes", "abcd-efgh\nijkl-mnop", "recovery-codes");
    UUID deleted = item(browser, "Deleted", OTHER, null);
    recentlyDelete(browser, deleted);
    for (UUID refused : List.of(theirs, authenticator, codes, deleted, UUID.randomUUID())) {
      var answer = make(browser, wanted("GOOD", mine, "BAD", refused));
      assertThat(answer.getStatus()).isEqualTo(409);
      assertThat(error(answer)).isEqualTo("RUN_TOKEN_ITEMS_REFUSED");
      assertThat(body(answer).path("items")).hasSize(1);
      assertThat(body(answer).path("items").get(0).asText()).isEqualTo(refused.toString());
    }
    assertThat(rows(owner)).isZero();
  }

  private void recentlyDelete(Signed browser, UUID item) throws Exception {
    assertThat(send(delete(ApiPaths.vaultItem(item.toString())).header("Origin", ORIGIN)
      .header("Cookie", browser.cookie()).header(BrowserCsrfComponents.HEADER, browser.csrf())).getStatus())
      .isLessThan(300);
  }

  @Test
  void aRequestThatIsNotExactlyRightMakesNothing() throws Exception {
    Owner owner = owner();
    Signed browser = browserSignInPasswordOnly(owner.email());
    UUID item = item(browser, "A", SECRET, null);
    UUID second = item(browser, "B", OTHER, null);
    for (String name : List.of("PATH", "LD_PRELOAD", "KEYNEST_TOKEN", "lower", "WITH-DASH", "", "PYTHONPATH", "A=B"))
      assertThat(error(make(browser, wanted(name, item)))).as(name).isEqualTo("RUN_TOKEN_VARIABLE_REFUSED");
    ObjectNode many = wanted();
    for (int i = 0; i < 26; i++)
      many.withArray("variables").addObject().put("name", "V" + i).put("itemId", UUID.randomUUID().toString());
    ObjectNode textDays = wanted("A", item).put("expiresInDays", "30");
    ObjectNode notAnId = wanted();
    notAnId.withArray("variables").addObject().put("name", "A").put("itemId", "1-2-3-4-5");
    ObjectNode extra = wanted();
    extra.withArray("variables").addObject().put("name", "A").put("itemId", item.toString()).put("value", "x");
    ObjectNode noPassword = wanted("A", item);
    noPassword.remove("password");
    for (ObjectNode wrong : List.of(wanted(), wanted("A", item, "A", second), wanted("A", item, "B", item), many,
      wanted("A", item).put("expiresInDays", 2), wanted("A", item).put("expiresInDays", 365), textDays, notAnId, extra,
      noPassword, wanted("A", item).put("password", ""), wanted("A", item).put("name", " "),
      wanted("A", item).put("name", "x".repeat(65)), wanted("A", item).put("name", "two\nlines"),
      wanted("A", item).put("owner", owner.id().toString()))) {
      var answer = make(browser, wrong);
      assertThat(answer.getStatus()).as(wrong.toString()).isEqualTo(400);
      assertThat(error(answer)).isEqualTo("RUN_TOKEN_INVALID_REQUEST");
    }
    var tooLong = make(browser, wanted("A", item).put("name", "x".repeat(300_000)));
    assertThat(tooLong.getStatus()).isEqualTo(413);
    assertThat(error(tooLong)).isEqualTo("RUN_TOKEN_REQUEST_TOO_LARGE");
    assertThat(rows(owner)).isZero();
    // Every length on offer, and no more tokens than allowed; an expired one makes room.
    for (int days : new int[]{1, 7, 30, 90})
      made(browser, wanted("A", item).put("expiresInDays", days));
    for (int i = 4; i < RunTokens.MAX_PER_OWNER; i++)
      made(browser, wanted("A", item));
    assertThat(error(make(browser, wanted("A", item)))).isEqualTo("RUN_TOKEN_LIMIT");
    CLOCK.advance(Duration.ofDays(1).toSeconds());
    Signed later = browserSignInPasswordOnly(owner.email());
    made(later, wanted("A", item));
    assertThat(rows(owner)).isEqualTo(RunTokens.MAX_PER_OWNER);
  }

  // ---- where a token works -----------------------------------------------------------------------------------------------

  @Test
  void everyRouteThatKnowsAnOwnerRefusesARunTokenExceptTheOneItIsFor() throws Exception {
    Owner owner = owner();
    Signed browser = browserSignInPasswordOnly(owner.email());
    UUID item = item(browser, "A", SECRET, null);
    Made made = made(browser, wanted("A", item));
    int refused = 0;
    int taken = 0;
    for (RouteAccessCatalog.Route route : catalog.routes()) {
      if (route.access() == RouteAccessCatalog.Access.PUBLIC)
        continue;
      String path = route.pattern()
        .replace("{id}", route.pattern().contains("run-tokens") ? made.id().toString() : item.toString())
        .replace("{providerId}", "openai");
      assertThat(path).doesNotContain("{");
      var answer = send(
        request(HttpMethod.valueOf(route.method()), path).header("Authorization", "Bearer " + made.token()));
      if (route.access() == RouteAccessCatalog.Access.RUN_TOKEN) {
        taken++;
        assertThat(answer.getStatus()).as(path).isEqualTo(200);
      } else {
        refused++;
        assertThat(answer.getStatus()).as(route.method() + " " + path).isEqualTo(401);
        assertThat(answer.getContentAsString()).doesNotContain(SECRET);
      }
    }
    assertThat(taken).isEqualTo(1);
    assertThat(refused).isGreaterThan(40);
    assertThat(rows(owner)).isEqualTo(1);
    // A public route ignores it, as it ignores any bearer.
    assertThat(send(get(ApiPaths.TOOLS_HEALTH).header("Authorization", "Bearer " + made.token())).getStatus())
      .isEqualTo(200);
  }

  @Test
  void theRunRouteTakesNothingButOneRunTokenAndNeverFromABrowserPage() throws Exception {
    Owner owner = enabledOwner();
    Signed browser = browserSignIn(owner);
    UUID item = item(browser, "A", SECRET, null);
    Made made = made(browser, wanted("A", item).put("code", nextCode(owner)));
    String bearer = "Bearer " + made.token();
    // Sessions of the token's own owner.
    assertThat(run(owner.token()).getStatus()).isEqualTo(401);
    assertThat(send(browserPost(ApiPaths.RUN_SECRETS, browser, json())).getStatus()).isEqualTo(403);
    assertThat(send(post(ApiPaths.RUN_SECRETS).header("Cookie", browser.cookie()).header(BrowserCsrfComponents.HEADER,
      browser.csrf())).getStatus()).isEqualTo(401);
    assertThat(send(post(ApiPaths.RUN_SECRETS)).getStatus()).isEqualTo(401);
    // Two credentials at once.
    assertThat(
      send(post(ApiPaths.RUN_SECRETS).header("Cookie", browser.cookie()).header("Authorization", bearer)).getStatus())
      .isEqualTo(400);
    assertThat(send(post(ApiPaths.RUN_SECRETS).header("Authorization", bearer, bearer)).getStatus()).isEqualTo(401);
    assertThat(send(post(ApiPaths.RUN_SECRETS).header("Authorization", "Basic " + made.token())).getStatus())
      .isEqualTo(401);
    // A page.
    for (String[] header : new String[][]{{"Origin", ORIGIN}, {"Origin", "null"}, {"Sec-Fetch-Site", "same-origin"},
      {"Sec-Fetch-Site", "none"}})
      assertThat(
        send(post(ApiPaths.RUN_SECRETS).header("Authorization", bearer).header(header[0], header[1])).getStatus())
        .as(header[0] + " " + header[1]).isEqualTo(403);
    // Other methods, and anything besides the token.
    assertThat(send(get(ApiPaths.RUN_SECRETS).header("Authorization", bearer)).getStatus()).isGreaterThanOrEqualTo(400);
    assertThat(send(post(ApiPaths.RUN_SECRETS + "?item=" + item).header("Authorization", bearer)).getStatus())
      .isEqualTo(400);
    assertThat(send(post(ApiPaths.RUN_SECRETS).header("Authorization", bearer).content("{}")).getStatus())
      .isEqualTo(400);
    assertThat(uses(made)).isZero();
    assertThat(run(made.token()).getStatus()).isEqualTo(200);
    assertThat(uses(made)).isEqualTo(1);
  }

  private long uses(Made made) {
    return jdbc.queryForObject("SELECT uses FROM run_tokens WHERE token_id = ?", Long.class, made.id());
  }

  @Test
  void aBearerSessionCanListAndRevokeButOnlyItsOwnersTokens() throws Exception {
    Owner owner = enabledOwner();
    Signed browser = browserSignIn(owner);
    Made made = made(browser, wanted("A", item(browser, "A", SECRET, null)).put("code", nextCode(owner)));
    Owner other = enabledOwner();
    var theirs = send(get(ApiPaths.ACCOUNT_RUN_TOKENS).header("Authorization", "Bearer " + other.token()));
    assertThat(body(theirs).path("tokens")).isEmpty();
    assertThat(send(post(revoke(made.id())).header("Authorization", "Bearer " + other.token())).getStatus())
      .isEqualTo(404);
    var mine = send(get(ApiPaths.ACCOUNT_RUN_TOKENS).header("Authorization", "Bearer " + owner.token()));
    assertThat(body(mine).path("tokens")).hasSize(1);
    assertThat(body(mine).path("available").asBoolean()).isFalse();
    assertThat(send(post(revoke(made.id())).header("Authorization", "Bearer " + owner.token())).getStatus())
      .isEqualTo(200);
    assertUnknown(made.token());
  }

  // ---- all or nothing -----------------------------------------------------------------------------------------------------

  @Test
  void oneItemThatCannotBeGivenStopsThemAll() throws Exception {
    Owner owner = owner();
    Signed browser = browserSignInPasswordOnly(owner.email());
    UUID good = item(browser, "Good", SECRET, null);
    UUID deleted = item(browser, "Deleted", OTHER, null);
    UUID damaged = item(browser, "Damaged", "xY4!zA5@bC6#dE7$fG8%", null);
    UUID mismatched = item(browser, "Mismatched", "sk_synthetic_0123456789", "api-token");
    Made made = made(browser, wanted("GOOD", good, "DELETED", deleted, "DAMAGED", damaged, "MISMATCHED", mismatched));
    assertThat(run(made.token()).getStatus()).isEqualTo(200);

    recentlyDelete(browser, deleted);
    assertUnavailable(made, "DELETED");
    byte[] envelope = jdbc.queryForObject("SELECT envelope_bytes FROM vault_items WHERE id = ?", byte[].class, damaged);
    byte[] broken = envelope.clone();
    broken[broken.length - 1] ^= 1;
    jdbc.update("UPDATE vault_items SET envelope_bytes = ? WHERE id = ?", broken, damaged);
    jdbc.update("UPDATE vault_items SET kind = 'login' WHERE id = ?", mismatched);
    assertUnavailable(made, "DELETED", "DAMAGED", "MISMATCHED");
    assertThat(uses(made)).as("a refused use isn't counted").isEqualTo(1);
    // Everything back as it was: the token works again.
    jdbc.update("UPDATE vault_items SET envelope_bytes = ? WHERE id = ?", envelope, damaged);
    jdbc.update("UPDATE vault_items SET kind = 'api-token' WHERE id = ?", mismatched);
    assertThat(
      send(browserPost(ApiPaths.VAULT_RECENTLY_DELETED + "/" + deleted + "/recover", browser, json())).getStatus())
      .isEqualTo(200);
    assertThat(run(made.token()).getStatus()).isEqualTo(200);
    // Gone for good.
    jdbc.update("DELETE FROM vault_items WHERE id = ?", good);
    assertUnavailable(made, "GOOD");
    assertThat(stored(owner, "RUN_TOKEN_USE")).hasSize(2);
  }

  /** ADR-0025: an item put back to an older state, whole and undamaged, isn't given out either. */
  @Test
  void anItemRolledBackToAnOlderPasswordIsNotGiven() throws Exception {
    Owner owner = owner();
    Signed browser = browserSignInPasswordOnly(owner.email());
    UUID id = item(browser, "Rotated", SECRET, null);
    Made made = made(browser, wanted("ROTATED", id));
    var older = jdbc.queryForMap("SELECT * FROM vault_items WHERE id = ?", id);
    var changed = send(put(ApiPaths.VAULT_ITEMS + "/" + id).contentType("application/json").header("Origin", ORIGIN)
      .header("Cookie", browser.cookie()).header(BrowserCsrfComponents.HEADER, browser.csrf())
      .content(json().put("label", "Rotated").put("password", OTHER).toString()));
    assertThat(changed.getStatus()).as(changed.getContentAsString()).isEqualTo(200);
    var newer = jdbc.queryForMap("SELECT * FROM vault_items WHERE id = ?", id);
    assertThat(run(made.token()).getContentAsString()).as("the new password after a rotation").contains(OTHER);
    writeBack(id, older);
    assertUnavailable(made, "ROTATED");
    writeBack(id, newer);
    assertThat(run(made.token()).getStatus()).isEqualTo(200);
  }

  private void writeBack(UUID id, java.util.Map<String, Object> row) {
    var columns = row.keySet().stream().filter(column -> !column.equalsIgnoreCase("id")).toList();
    var values = new ArrayList<Object>(columns.stream().map(row::get).toList());
    values.add(id);
    assertThat(jdbc.update("UPDATE vault_items SET "
      + String.join(", ", columns.stream().map(column -> column + " = ?").toList()) + " WHERE id = ?",
      values.toArray())).isEqualTo(1);
  }

  private void assertUnavailable(Made made, String... variables) throws Exception {
    var answer = run(made.token());
    assertThat(answer.getStatus()).isEqualTo(409);
    assertThat(answer.getHeader("Cache-Control")).contains("no-store");
    assertThat(error(answer)).isEqualTo("RUN_SECRET_UNAVAILABLE");
    List<String> named = new ArrayList<>();
    body(answer).path("variables").forEach(name -> named.add(name.asText()));
    assertThat(named).containsExactly(variables);
    assertThat(answer.getContentAsString()).doesNotContain(SECRET, OTHER, "xY4!", "sk_synthetic");
  }

  // ---- when it stops ---------------------------------------------------------------------------------------------------------

  @Test
  void aTokenWorksToTheLastSecondAndTheCleanupDeletesItAfterwards() throws Exception {
    Owner owner = owner();
    Signed browser = browserSignInPasswordOnly(owner.email());
    UUID item = item(browser, "A", SECRET, null);
    Made made = made(browser, wanted("A", item).put("expiresInDays", 1));
    Made longer = made(browser, wanted("A", item).put("expiresInDays", 7));
    var expires = jdbc
      .queryForObject("SELECT expires_at FROM run_tokens WHERE token_id = ?", OffsetDateTime.class, made.id())
      .toInstant();
    CLOCK.advance(Duration.between(CLOCK.instant(), expires).toSeconds() - 1);
    assertThat(run(made.token()).getStatus()).isEqualTo(200);
    CLOCK.advance(2);
    assertUnknown(made.token());
    assertThat(tokens(browserSignInPasswordOnly(owner.email())).path("tokens")).hasSize(1);
    assertThat(RunTokenTestAccess.removeUnusable(tokens)).isPositive();
    assertThat(rows(owner)).isEqualTo(1);
    assertThat(run(longer.token()).getStatus()).isEqualTo(200);
  }

  @Test
  void everythingThatSignsTheOwnerOutElsewhereEndsTheirTokensAndRecordsEach() throws Exception {
    // The password, from the browser.
    Owner browserChange = owner();
    Signed browser = browserSignInPasswordOnly(browserChange.email());
    List<Made> ended = twoTokens(browser);
    assertThat(changePassword(browser, PASSWORD, NEXT_PASSWORD).getStatus()).isEqualTo(200);
    assertEnded(browserChange, ended);

    // The password, with a bearer.
    Owner bearerChange = owner();
    ended = twoTokens(browserSignInPasswordOnly(bearerChange.email()));
    assertThat(send(post(ApiPaths.AUTH_PASSWORD_CHANGE).contentType("application/json")
      .header("Authorization", "Bearer " + bearer(bearerChange))
      .content(json().put("currentPassword", PASSWORD).put("newPassword", NEXT_PASSWORD).toString())).getStatus())
      .isEqualTo(200);
    assertEnded(bearerChange, ended);

    // Sign out everywhere, both ways in.
    Owner browserOut = owner();
    Signed leaving = browserSignInPasswordOnly(browserOut.email());
    ended = twoTokens(leaving);
    assertThat(send(control(post(ApiPaths.BROWSER_LOGOUT_ALL)).header("Cookie", leaving.cookie())
      .header(BrowserCsrfComponents.HEADER, leaving.csrf()).content(json().put("currentPassword", PASSWORD).toString()))
      .getStatus()).isEqualTo(204);
    assertEnded(browserOut, ended);
    Owner bearerOut = owner();
    ended = twoTokens(browserSignInPasswordOnly(bearerOut.email()));
    assertThat(send(post(ApiPaths.AUTH_LOGOUT_ALL).contentType("application/json")
      .header("Authorization", "Bearer " + bearer(bearerOut))
      .content(json().put("accountPassword", PASSWORD).toString())).getStatus()).isEqualTo(200);
    assertEnded(bearerOut, ended);

    // Two-step sign-in turned on; turning it off signs nobody out, so tokens stay.
    Owner twoStep = owner();
    ended = twoTokens(browserSignInPasswordOnly(twoStep.email()));
    Owner on = enable(twoStep);
    assertEnded(twoStep, ended);
    Signed after = browserSignIn(on);
    Made stays = made(after, wanted("A", item(after, "C", OTHER, null)).put("code", nextCode(on)));
    assertThat(send(browserPost(ApiPaths.ACCOUNT_SECOND_FACTOR_RECOVERY_CODES, after,
      json().put("password", PASSWORD).put("code", nextCode(on)))).getStatus()).isEqualTo(200);
    assertThat(send(browserPost(ApiPaths.ACCOUNT_SECOND_FACTOR_DISABLE, after,
      json().put("password", PASSWORD).put("code", nextCode(on)))).getStatus()).isEqualTo(200);
    assertThat(run(stays.token()).getStatus()).isEqualTo(200);
    // Signing out of one browser ends no token either.
    assertThat(send(control(post(ApiPaths.BROWSER_LOGOUT)).header("Cookie", after.cookie())
      .header(BrowserCsrfComponents.HEADER, after.csrf()).content("{}")).getStatus()).isEqualTo(204);
    assertThat(run(stays.token()).getStatus()).isEqualTo(200);

    // An account that is gone.
    jdbc.update("DELETE FROM users WHERE id = ?", on.id());
    assertThat(rows(on)).isZero();
    assertUnknown(stays.token());
  }

  private List<Made> twoTokens(Signed browser) throws Exception {
    UUID item = item(browser, "A", SECRET, null);
    return List.of(made(browser, wanted("A", item)), made(browser, wanted("B", item)));
  }

  private String bearer(Owner owner) throws Exception {
    return body(send(post(ApiPaths.AUTH_LOGIN).contentType("application/json")
      .content(json().put("email", owner.email()).put("password", PASSWORD).toString()))).path("token").asText();
  }

  private void assertEnded(Owner owner, List<Made> ended) throws Exception {
    assertThat(rows(owner)).isZero();
    for (Made made : ended)
      assertUnknown(made.token());
    assertThat(stored(owner, "RUN_TOKEN_REVOKE"))
      .containsExactlyInAnyOrderElementsOf(ended.stream().map(Made::id).toList());
  }

  // ---- tampering --------------------------------------------------------------------------------------------------------------

  @Test
  void aRowChangedInTheDatabaseIsRefused() throws Exception {
    Owner owner = owner();
    Signed browser = browserSignInPasswordOnly(owner.email());
    Owner other = owner();
    UUID item = item(browser, "A", SECRET, null);
    Made made = made(browser, wanted("A", item).put("expiresInDays", 1));
    Made wide = made(browser, wanted("A", item, "B", item(browser, "B", OTHER, null)));
    String where = " WHERE token_id = '" + made.id() + "'";
    byte[] digest = jdbc.queryForObject("SELECT token_digest FROM run_tokens" + where, byte[].class);
    byte[] sealed = jdbc.queryForObject("SELECT sealed_details FROM run_tokens" + where, byte[].class);
    byte[] wideSealed = jdbc.queryForObject("SELECT sealed_details FROM run_tokens WHERE token_id = ?", byte[].class,
      wide.id());
    OffsetDateTime expires = jdbc.queryForObject("SELECT expires_at FROM run_tokens" + where, OffsetDateTime.class);

    jdbc.update("UPDATE run_tokens SET expires_at = ?" + where, expires.plusDays(60));
    assertUnknown(made.token());
    JsonNode listed = tokens(browser).path("tokens");
    assertThat(listed.findValuesAsText("readable")).containsExactlyInAnyOrder("true", "false");
    jdbc.update("UPDATE run_tokens SET expires_at = ?" + where, expires);
    jdbc.update("UPDATE run_tokens SET owner_id = ?" + where, other.id());
    assertUnknown(made.token());
    jdbc.update("UPDATE run_tokens SET owner_id = ?" + where, owner.id());
    jdbc.update("UPDATE run_tokens SET row_version = 2" + where);
    assertUnknown(made.token());
    jdbc.update("UPDATE run_tokens SET row_version = 1" + where);
    jdbc.update("UPDATE run_tokens SET sealed_details = ?" + where, wideSealed);
    assertUnknown(made.token());
    jdbc.update("UPDATE run_tokens SET sealed_details = ?" + where, (Object) new byte[]{1, 2, 3});
    assertUnknown(made.token());
    jdbc.update("UPDATE run_tokens SET sealed_details = ?" + where, sealed);
    assertThat(run(made.token()).getStatus()).isEqualTo(200);

    // Another token's digest on this row, another ID, and a row written by hand for a token someone made up.
    String forged = RunTokens.PREFIX + "Z".repeat(43);
    byte[] forgedDigest = RunTokens.digestOf(forged).orElseThrow();
    jdbc.update("UPDATE run_tokens SET token_digest = ?" + where, forgedDigest);
    assertUnknown(forged);
    jdbc.update("UPDATE run_tokens SET token_digest = ?" + where, digest);
    UUID renamed = UUID.randomUUID();
    jdbc.update("UPDATE run_tokens SET token_id = ?" + where, renamed);
    assertUnknown(made.token());
    jdbc.update("UPDATE run_tokens SET token_id = ? WHERE token_id = ?", made.id(), renamed);
    jdbc.update("INSERT INTO run_tokens (token_id, owner_id, token_digest, sealed_details, row_version, created_at, "
      + "expires_at, uses) SELECT ?, owner_id, ?, sealed_details, row_version, created_at, expires_at, 0 FROM run_tokens"
      + where, UUID.randomUUID(), forgedDigest);
    assertUnknown(forged);
    assertThat(run(made.token()).getStatus()).isEqualTo(200);
  }

  // ---- the record --------------------------------------------------------------------------------------------------------------

  @Test
  void nothingIsMadeUsedOrEndedWhenItsEventCannotBeWritten() throws Exception {
    Owner owner = owner();
    Signed browser = browserSignInPasswordOnly(owner.email());
    UUID item = item(browser, "A", SECRET, null);
    Made made = made(browser, wanted("A", item));
    jdbc.execute("ALTER TABLE security_events RENAME COLUMN run_token_id TO run_token_hidden");
    try {
      var used = run(made.token());
      assertThat(used.getStatus()).isEqualTo(503);
      assertThat(error(used)).isEqualTo("RUN_UNAVAILABLE");
      assertThat(used.getContentAsString()).doesNotContain(SECRET);
      assertThat(error(make(browser, wanted("A", item)))).isEqualTo("RUN_TOKEN_FAILED");
      assertThat(error(send(browserPost(revoke(made.id()), browser, json())))).isEqualTo("RUN_TOKEN_FAILED");
      assertThat(changePassword(browser, PASSWORD, NEXT_PASSWORD).getStatus()).isGreaterThanOrEqualTo(500);
    } finally {
      jdbc.execute("ALTER TABLE security_events RENAME COLUMN run_token_hidden TO run_token_id");
    }
    assertThat(rows(owner)).isEqualTo(1);
    assertThat(uses(made)).isZero();
    assertThat(run(made.token()).getStatus()).as("still there, with the same password and session").isEqualTo(200);
    assertThat(tokens(browser).path("tokens")).hasSize(1);
  }

  @Test
  void aRevocationThatRacesAUseEitherComesFirstOrIsFollowedByNone() throws Exception {
    Owner owner = owner();
    Signed browser = browserSignInPasswordOnly(owner.email());
    UUID item = item(browser, "A", SECRET, null);
    for (int i = 0; i < 8; i++) {
      Made made = made(browser, wanted("A", item));
      var statuses = together(() -> run(made.token()).getStatus(), () -> run(made.token()).getStatus(),
        () -> send(browserPost(revoke(made.id()), browser, json())).getStatus());
      assertThat(statuses.get(2)).isEqualTo(200);
      assertThat(statuses.subList(0, 2)).allMatch(status -> status == 200 || status == 401);
      long used = statuses.subList(0, 2).stream().filter(status -> status == 200).count();
      assertThat(jdbc.queryForObject(
        "SELECT COUNT(*) FROM security_events WHERE run_token_id = ? AND action = " + "'RUN_TOKEN_USE'", Long.class,
        made.id())).isEqualTo(used);
      assertUnknown(made.token());
    }
  }

  @Test
  void aBackupNeverHoldsAToken() throws Exception {
    Owner owner = owner();
    Signed browser = browserSignInPasswordOnly(owner.email());
    Made made = made(browser, wanted("DATABASE_PASSWORD", item(browser, "Item", SECRET, null)));
    ObjectNode all = json().put("destination", "keynest").put("scope", "all");
    String snapshot = body(send(browserPost(ApiPaths.VAULT_EXPORT_PREVIEW, browser, all))).path("snapshot").asText();
    String phrase = "Synthetic backup passphrase!42";
    var file = send(browserPost(ApiPaths.VAULT_EXPORT_DOWNLOAD, browser,
      all.put("snapshot", snapshot).put("accountPassword", PASSWORD).put("backupPassphrase", phrase)));
    assertThat(file.getStatus()).isEqualTo(200);
    assertThat(new EncryptedVaultBackup().decrypt(file.getContentAsByteArray(), phrase.toCharArray()).toString())
      .contains("Item").doesNotContain("Website deploy", "DATABASE_PASSWORD", made.id().toString(), made.token());
  }
}
