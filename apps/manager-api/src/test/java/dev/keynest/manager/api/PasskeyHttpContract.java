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
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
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
 * ADR-0034 build step 1 over HTTP, on H2 and PostgreSQL, with a software authenticator: adding a passkey, signing in
 * and unlocking with it, the step-up check, the Passkey required switch on every route that takes a code (the bearer
 * route included), and the refusals of §11: a challenge from another step, session or sign-in, replayed and expired
 * challenges, a counter that goes back, another owner's passkey, the password changed mid-ceremony, attempts and the
 * sign-in budget, the last passkey kept while the switch is on, and passkeys removed with two-step sign-in.
 */
@SpringBootTest(properties = {"keynest.rate-limit.enabled=false", "keynest.second-factor.setup-enabled=true",
  "keynest.login-throttle.failure-limit=50", "keynest.browser-session.enabled=true",
  "keynest.browser-session.origin=https://keynest.example"})
@AutoConfigureMockMvc
abstract class PasskeyHttpContract {
  private static final String ORIGIN = "https://keynest.example";
  private static final String RP_ID = "keynest.example";
  private static final String PASSWORD = "Synthetic passkey passphrase!42";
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
  @Autowired
  dev.keynest.manager.auth.secondfactor.SecondFactorService secondFactors;
  @Autowired
  dev.keynest.manager.auth.UserAccountRepository users;
  @Autowired
  org.springframework.transaction.PlatformTransactionManager transactions;

  private String client;

  static Clock testClock() {
    return CLOCK;
  }

  @BeforeEach
  void client() {
    client = "10.78." + java.util.concurrent.ThreadLocalRandom.current().nextInt(256) + "."
      + java.util.concurrent.ThreadLocalRandom.current().nextInt(1, 255);
    CLOCK.advance(120);
    CLOCK.toMidStep();
  }

  // ---- adding, signing in, unlocking -------------------------------------------------------------------------------

  @Test
  void aPasskeySignsTheBrowserInAndUnlocksReveals() throws Exception {
    Owner owner = enabledOwner();
    Signed browser = browserSignIn(owner);
    JsonNode status = body(send(browserGet(ApiPaths.ACCOUNT_SECOND_FACTOR, browser)));
    assertThat(status.path("passkeysAvailable").asBoolean()).isTrue();
    assertThat(status.path("passkeys").asInt()).isZero();
    assertThat(status.path("passkeyRequired").asBoolean()).isFalse();

    var authenticator = authenticator();
    var options = send(browserPost(ApiPaths.ACCOUNT_PASSKEYS_OPTIONS, browser,
      json().put("password", PASSWORD).put("code", nextCode(owner))));
    assertThat(options.getStatus()).isEqualTo(200);
    assertThat(options.getHeader("Cache-Control")).contains("no-store");
    JsonNode creation = body(options).path("options");
    assertThat(creation.path("rp").path("id").asText()).isEqualTo(RP_ID);
    assertThat(creation.path("user").path("name").asText()).isEqualTo(owner.email());
    var added = send(browserPost(ApiPaths.ACCOUNT_PASSKEYS, browser,
      json().put("name", "  Laptop  ").put("credential", authenticator.register(creation))));
    assertThat(added.getStatus()).isEqualTo(200);
    assertThat(body(added).path("name").asText()).isEqualTo("Laptop");
    assertThat(body(added).path("lastUsedAt").isNull()).isTrue();
    String credentialId = Base64.getUrlEncoder().withoutPadding().encodeToString(authenticator.credentialId());
    var listed = send(browserGet(ApiPaths.ACCOUNT_PASSKEYS, browser));
    assertThat(listed.getStatus()).isEqualTo(200);
    assertThat(body(listed).path("passkeys")).hasSize(1);
    assertThat(listed.getContentAsString()).doesNotContain(credentialId);
    assertThat(events("PASSKEY_ADD", "SUCCESS")).isPositive();
    assertThat(events("PASSKEY_OPTIONS", "SUCCESS")).isPositive();

    // The password step now offers the passkey for the same sign-in, after the password and not before.
    BrowserStart start = browserPassword(owner.email());
    JsonNode request = start.json().path("passkey");
    assertThat(request.path("rpId").asText()).isEqualTo(RP_ID);
    assertThat(request.path("allowCredentials").findValuesAsText("id")).containsExactly(credentialId);
    assertThat(start.json().has("passkeyRequired")).isFalse();
    String response = authenticator.sign(request);
    var signedIn = send(browserFinish(start, "passkey", response));
    assertThat(signedIn.getStatus()).isEqualTo(200);
    assertThat(cookie(signedIn, BrowserCredentialParser.SESSION_COOKIE)).isNotNull();
    assertThat(events("AUTH_SECOND_FACTOR_PASSKEY", "SUCCESS")).isPositive();
    org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(5))
      .untilAsserted(() -> assertThat(jdbc.queryForObject(
        "SELECT COUNT(*) FROM security_events WHERE account_id = ? AND action = " + "'AUTH_SECOND_FACTOR_PASSKEY'",
        Integer.class, owner.id())).as("the finished sign-in names the account").isEqualTo(1));
    assertThat(
      jdbc.queryForObject("SELECT COUNT(*) FROM account_passkeys WHERE owner_id = ? AND last_used_at IS NOT " + "NULL",
        Integer.class, owner.id()))
      .isEqualTo(1);
    // A replay of the same response finds neither the challenge nor its passkey challenge.
    assertThat(send(browserFinish(browserPassword(owner.email()), "passkey", response)).getStatus()).isEqualTo(401);

    // Unlock: a check for this session and step, then the password and the passkey.
    Signed session = signed(signedIn);
    JsonNode unlockOptions = check(session, "unlock");
    String unlockResponse = authenticator.sign(unlockOptions);
    assertThat(unlock(session, json().put("currentPassword", PASSWORD).put("passkey", unlockResponse)).getStatus())
      .isEqualTo(204);
    assertThat(events("BROWSER_UNLOCK_PASSKEY", "SUCCESS")).isPositive();
    var replayed = unlock(session, json().put("currentPassword", PASSWORD).put("passkey", unlockResponse));
    assertThat(replayed.getStatus()).isEqualTo(403);
    assertThat(replayed.getContentAsString()).isEqualTo("{\"error\":\"browser_passkey_incorrect\"}");
    // A wrong password is still the password refusal, and spends nothing.
    var wrongPassword = unlock(session, json().put("currentPassword", "Not the passphrase!42").put("passkey",
      authenticator.sign(check(session, "unlock"))));
    assertThat(wrongPassword.getContentAsString()).isEqualTo("{\"error\":\"browser_password_incorrect\"}");
  }

  @Test
  void aChallengeWorksOnlyForItsOwnStepSessionAndSignIn() throws Exception {
    Owner owner = enabledOwner();
    Signed browser = browserSignIn(owner);
    var authenticator = addPasskey(owner, browser, "Key");
    Signed other = browserSignIn(owner);

    // An unlock challenge cannot finish a sign-in.
    BrowserStart start = browserPassword(owner.email());
    assertThat(send(browserFinish(start, "passkey", authenticator.sign(check(browser, "unlock")))).getStatus())
      .isEqualTo(401);
    // A sign-in passkey challenge cannot unlock.
    BrowserStart second = browserPassword(owner.email());
    var crossed = unlock(browser,
      json().put("currentPassword", PASSWORD).put("passkey", authenticator.sign(second.json().path("passkey"))));
    assertThat(crossed.getContentAsString()).isEqualTo("{\"error\":\"browser_passkey_incorrect\"}");
    // Another session's unlock challenge cannot unlock this one.
    var otherSession = unlock(browser,
      json().put("currentPassword", PASSWORD).put("passkey", authenticator.sign(check(other, "unlock"))));
    assertThat(otherSession.getContentAsString()).isEqualTo("{\"error\":\"browser_passkey_incorrect\"}");
    // A challenge for adding a passkey cannot turn the switch on.
    var wrongStep = send(browserPost(ApiPaths.ACCOUNT_PASSKEYS_REQUIRED, browser, json().put("required", true)
      .put("password", PASSWORD).put("passkey", authenticator.sign(check(browser, "add")))));
    assertThat(wrongStep.getStatus()).isEqualTo(403);
    assertThat(body(wrongStep).path("code").asText()).isEqualTo("PASSKEY_INVALID");
    // A challenge the API never issued.
    authenticator.challengeOverride = new byte[32];
    var unknown = unlock(browser,
      json().put("currentPassword", PASSWORD).put("passkey", authenticator.sign(check(browser, "unlock"))));
    assertThat(unknown.getContentAsString()).isEqualTo("{\"error\":\"browser_passkey_incorrect\"}");
    authenticator.challengeOverride = null;
    // The bearer code step never takes a passkey.
    var bearer = send(post(ApiPaths.AUTH_LOGIN_SECOND_FACTOR).contentType("application/json")
      .content(json().put("challenge", challenge(owner)).put("passkey", "{}").toString()));
    assertThat(bearer.getStatus()).isEqualTo(400);
    // An expired challenge.
    JsonNode late = check(browser, "unlock");
    CLOCK.advance(5 * 60 + 1);
    assertThat(unlock(browser, json().put("currentPassword", PASSWORD).put("passkey", authenticator.sign(late)))
      .getContentAsString()).isEqualTo("{\"error\":\"browser_passkey_incorrect\"}");
    // The right one still works.
    assertThat(unlock(browser,
      json().put("currentPassword", PASSWORD).put("passkey", authenticator.sign(check(browser, "unlock")))).getStatus())
      .isEqualTo(204);
  }

  @Test
  void aRefusedPasskeySpendsAnAttemptAndCountsAsAFailedSignIn() throws Exception {
    Owner owner = enabledOwner();
    Signed browser = browserSignIn(owner);
    var authenticator = addPasskey(owner, browser, "Key");
    BrowserStart start = browserPassword(owner.email());
    authenticator.origin = "https://keynest.example.evil";
    var phished = send(browserFinish(start, "passkey", authenticator.sign(start.json().path("passkey"))));
    assertThat(phished.getStatus()).isEqualTo(401);
    assertThat(cookie(phished, BrowserCredentialParser.SESSION_COOKIE)).isNull();
    assertThat(attemptsLeft(owner)).isEqualTo(4);
    assertThat(events("AUTH_SECOND_FACTOR", "REJECTED")).isPositive();
    // Its passkey challenge was spent with the guess; the code still finishes this sign-in.
    authenticator.origin = ORIGIN;
    assertThat(send(browserFinish(start, "passkey", authenticator.sign(start.json().path("passkey")))).getStatus())
      .isEqualTo(401);
    assertThat(send(browserFinish(start, "code", nextCode(owner))).getStatus()).isEqualTo(200);
  }

  @Test
  void aCounterThatDoesNotMoveForwardIsRefusedAndRecorded() throws Exception {
    Owner owner = enabledOwner();
    Signed browser = browserSignIn(owner);
    var authenticator = authenticator();
    authenticator.counter = 7;
    addPasskey(owner, browser, "Security key", authenticator);
    JsonNode options = check(browser, "unlock");
    var cloned = unlock(browser,
      json().put("currentPassword", PASSWORD).put("passkey", authenticator.signAt(options, 7)));
    assertThat(cloned.getContentAsString()).isEqualTo("{\"error\":\"browser_passkey_incorrect\"}");
    assertThat(events("PASSKEY_COUNTER_REFUSED", "REJECTED")).isPositive();
    assertThat(unlock(browser,
      json().put("currentPassword", PASSWORD).put("passkey", authenticator.signAt(check(browser, "unlock"), 8)))
      .getStatus()).isEqualTo(204);
    assertThat(
      jdbc.queryForObject("SELECT sign_count FROM account_passkeys WHERE owner_id = ?", Long.class, owner.id()))
      .isEqualTo(8);
  }

  @Test
  void anotherOwnersPasskeyOrAChangedPasswordIsRefused() throws Exception {
    Owner owner = enabledOwner();
    Signed browser = browserSignIn(owner);
    addPasskey(owner, browser, "Mine");
    Owner other = enabledOwner();
    Signed otherBrowser = browserSignIn(other);
    var theirs = addPasskey(other, otherBrowser, "Theirs");
    // The other owner's passkey answers this owner's sign-in challenge: not among this owner's passkeys.
    BrowserStart start = browserPassword(owner.email());
    assertThat(send(browserFinish(start, "passkey", theirs.sign(start.json().path("passkey")))).getStatus())
      .isEqualTo(401);
    // The password changes between the password step and the passkey.
    var mine = addPasskey(owner, browser, "Second");
    BrowserStart stale = browserPassword(owner.email());
    jdbc.update("UPDATE users SET password_hash = ? WHERE id = ?",
      passwords.hash(PasswordHashingService.Work.startup(), "Another synthetic passphrase!42"), owner.id());
    assertThat(send(browserFinish(stale, "passkey", mine.sign(stale.json().path("passkey")))).getStatus())
      .isEqualTo(401);
  }

  // ---- Passkey required ------------------------------------------------------------------------------------------

  @Test
  void passkeyRequiredStopsCodesOnEveryRoute() throws Exception {
    Owner owner = enabledOwner();
    Signed browser = browserSignIn(owner);
    Signed other = browserSignIn(owner);
    var authenticator = addPasskey(owner, browser, "Phone");
    // Turning it on needs a passkey, not a code.
    var withCode = send(browserPost(ApiPaths.ACCOUNT_PASSKEYS_REQUIRED, browser,
      json().put("required", true).put("password", PASSWORD).put("code", nextCode(owner))));
    assertThat(withCode.getStatus()).isEqualTo(403);
    assertThat(body(withCode).path("code").asText()).isEqualTo("SECOND_FACTOR_PASSKEY_REQUIRED");
    var on = send(browserPost(ApiPaths.ACCOUNT_PASSKEYS_REQUIRED, browser, json().put("required", true)
      .put("password", PASSWORD).put("passkey", authenticator.sign(check(browser, "required")))));
    assertThat(on.getStatus()).isEqualTo(200);
    assertThat(body(on).path("required").asBoolean()).isTrue();
    assertThat(events("PASSKEY_REQUIRED_ON", "SUCCESS")).isPositive();
    // Every other session (bearer and browser) may have been made with a code: signed out. This one stays.
    assertThat(me(owner.token())).isEqualTo(401);
    assertThat(send(browserGet(ApiPaths.ACCOUNT_SECOND_FACTOR, other)).getStatus()).isEqualTo(401);
    JsonNode status = body(send(browserGet(ApiPaths.ACCOUNT_SECOND_FACTOR, browser)));
    assertThat(status.path("passkeyRequired").asBoolean()).isTrue();
    assertThat(status.path("passkeys").asInt()).isEqualTo(1);

    // Bearer sign-in: a right code is refused without being checked (no attempt spent); a recovery code works.
    String challenge = challenge(owner);
    var code = send(bearerSecondStep(challenge, "code", nextCode(owner)));
    assertThat(code.getStatus()).isEqualTo(401);
    assertThat(attemptsLeft(owner)).isEqualTo(5);
    assertThat(send(bearerSecondStep(challenge, "recoveryCode", owner.recovery().get(0))).getStatus()).isEqualTo(200);
    // Browser sign-in: the answer says so; a code is refused, a passkey works.
    BrowserStart start = browserPassword(owner.email());
    assertThat(start.json().path("passkeyRequired").asBoolean()).isTrue();
    assertThat(send(browserFinish(start, "code", nextCode(owner))).getStatus()).isEqualTo(401);
    assertThat(send(browserFinish(start, "passkey", authenticator.sign(start.json().path("passkey")))).getStatus())
      .isEqualTo(200);
    // Unlock: a code, or nothing, is refused with its own answer.
    var unlockCode = unlock(browser, json().put("currentPassword", PASSWORD).put("code", nextCode(owner)));
    assertThat(unlockCode.getContentAsString()).isEqualTo("{\"error\":\"browser_passkey_required\"}");
    var unlockNothing = unlock(browser, json().put("currentPassword", PASSWORD));
    assertThat(unlockNothing.getContentAsString()).isEqualTo("{\"error\":\"browser_passkey_required\"}");
    // New recovery codes: a code is refused, a passkey works.
    var codesWithCode = send(browserPost(ApiPaths.ACCOUNT_SECOND_FACTOR_RECOVERY_CODES, browser,
      json().put("password", PASSWORD).put("code", nextCode(owner))));
    assertThat(codesWithCode.getStatus()).isEqualTo(403);
    assertThat(body(codesWithCode).path("code").asText()).isEqualTo("SECOND_FACTOR_PASSKEY_REQUIRED");
    var codes = send(browserPost(ApiPaths.ACCOUNT_SECOND_FACTOR_RECOVERY_CODES, browser,
      json().put("password", PASSWORD).put("passkey", authenticator.sign(check(browser, "recovery-codes")))));
    assertThat(codes.getStatus()).isEqualTo(200);
    List<String> recovery = new ArrayList<>();
    body(codes).path("recoveryCodes").forEach(node -> recovery.add(node.asText()));
    // Adding a passkey: a code is refused, a passkey works.
    var addWithCode = send(browserPost(ApiPaths.ACCOUNT_PASSKEYS_OPTIONS, browser,
      json().put("password", PASSWORD).put("code", nextCode(owner))));
    assertThat(body(addWithCode).path("code").asText()).isEqualTo("SECOND_FACTOR_PASSKEY_REQUIRED");
    var addWithPasskey = send(browserPost(ApiPaths.ACCOUNT_PASSKEYS_OPTIONS, browser,
      json().put("password", PASSWORD).put("passkey", authenticator.sign(check(browser, "add")))));
    assertThat(addWithPasskey.getStatus()).isEqualTo(200);
    // Turning two-step sign-in off: a code is refused.
    var disable = send(browserPost(ApiPaths.ACCOUNT_SECOND_FACTOR_DISABLE, browser,
      json().put("password", PASSWORD).put("code", nextCode(owner))));
    assertThat(body(disable).path("code").asText()).isEqualTo("SECOND_FACTOR_PASSKEY_REQUIRED");
    // The last passkey stays while the switch is on.
    String id = body(send(browserGet(ApiPaths.ACCOUNT_PASSKEYS, browser))).path("passkeys").get(0).path("id").asText();
    var last = send(browserPost(remove(id), browser, json().put("password", PASSWORD)));
    assertThat(last.getStatus()).isEqualTo(409);
    assertThat(body(last).path("code").asText()).isEqualTo("PASSKEY_LAST_REQUIRED");
    // A recovery code turns the switch off (the way back when every passkey is lost); then the passkey can go.
    var off = send(browserPost(ApiPaths.ACCOUNT_PASSKEYS_REQUIRED, browser,
      json().put("required", false).put("password", PASSWORD).put("recoveryCode", recovery.get(0))));
    assertThat(off.getStatus()).isEqualTo(200);
    assertThat(events("PASSKEY_REQUIRED_OFF", "SUCCESS")).isPositive();
    assertThat(send(browserPost(remove(id), browser, json().put("password", PASSWORD))).getStatus()).isEqualTo(200);
    assertThat(body(send(browserGet(ApiPaths.ACCOUNT_PASSKEYS, browser))).path("passkeys")).isEmpty();
    assertThat(events("PASSKEY_REMOVE", "SUCCESS")).isPositive();
    // Codes work again.
    assertThat(send(bearerSecondStep(challenge(owner), "code", nextCode(owner))).getStatus()).isEqualTo(200);
  }

  @Test
  void turningTwoStepSignInOffRemovesThePasskeys() throws Exception {
    Owner owner = enabledOwner();
    Signed browser = browserSignIn(owner);
    var authenticator = addPasskey(owner, browser, "Key");
    var newCodes = send(browserPost(ApiPaths.ACCOUNT_SECOND_FACTOR_RECOVERY_CODES, browser,
      json().put("password", PASSWORD).put("passkey", authenticator.sign(check(browser, "recovery-codes")))));
    assertThat(newCodes.getStatus()).isEqualTo(200);
    var disabled = send(browserPost(ApiPaths.ACCOUNT_SECOND_FACTOR_DISABLE, browser,
      json().put("password", PASSWORD).put("passkey", authenticator.sign(check(browser, "disable")))));
    assertThat(disabled.getStatus()).isEqualTo(200);
    assertThat(
      jdbc.queryForObject("SELECT COUNT(*) FROM account_passkeys WHERE owner_id = ?", Integer.class, owner.id()))
      .isZero();
    assertThat(
      jdbc.queryForObject("SELECT COUNT(*) FROM passkey_ceremonies WHERE owner_id = ?", Integer.class, owner.id()))
      .isZero();
    // With two-step sign-in off there is nothing to check a passkey for.
    var none = send(control(post(ApiPaths.BROWSER_PASSKEY_CHECK)).header("Cookie", browser.cookie())
      .header(BrowserCsrfComponents.HEADER, browser.csrf()).content(json().put("purpose", "unlock").toString()));
    assertThat(none.getStatus()).isEqualTo(409);
    // And unlock takes the password alone again.
    assertThat(unlock(browser, json().put("currentPassword", PASSWORD)).getStatus()).isEqualTo(204);
  }

  @Test
  void aSpentOrStaleStepUpChallengeIsRefused() throws Exception {
    Owner owner = enabledOwner();
    Signed browser = browserSignIn(owner);
    var authenticator = addPasskey(owner, browser, "Key");
    // A refused passkey spends its challenge: the right response to the same challenge is refused after it.
    JsonNode options = check(browser, "unlock");
    authenticator.origin = "https://keynest.example.evil";
    assertThat(unlock(browser, json().put("currentPassword", PASSWORD).put("passkey", authenticator.sign(options)))
      .getContentAsString()).isEqualTo("{\"error\":\"browser_passkey_incorrect\"}");
    authenticator.origin = ORIGIN;
    assertThat(unlock(browser, json().put("currentPassword", PASSWORD).put("passkey", authenticator.sign(options)))
      .getContentAsString()).isEqualTo("{\"error\":\"browser_passkey_incorrect\"}");
    // The password changes after the check (here written directly, so the session stays): the challenge was issued
    // for the old password and is refused, even with the new password.
    String newPassword = "Changed synthetic passphrase!42";
    JsonNode beforeChange = check(browser, "unlock");
    JsonNode creation = body(send(browserPost(ApiPaths.ACCOUNT_PASSKEYS_OPTIONS, browser,
      json().put("password", PASSWORD).put("code", nextCode(owner))))).path("options");
    jdbc.update("UPDATE users SET password_hash = ? WHERE id = ?",
      passwords.hash(PasswordHashingService.Work.startup(), newPassword), owner.id());
    assertThat(
      unlock(browser, json().put("currentPassword", newPassword).put("passkey", authenticator.sign(beforeChange)))
        .getContentAsString())
      .isEqualTo("{\"error\":\"browser_passkey_incorrect\"}");
    var register = send(browserPost(ApiPaths.ACCOUNT_PASSKEYS, browser,
      json().put("name", "Late").put("credential", authenticator().register(creation))));
    assertThat(body(register).path("code").asText()).isEqualTo("PASSKEY_INVALID");
    assertThat(unlock(browser,
      json().put("currentPassword", newPassword).put("passkey", authenticator.sign(check(browser, "unlock"))))
      .getStatus()).isEqualTo(204);
  }

  @Test
  void theSwitchEndsEarlierChallengesAndARefusedRecoveryCodeChangesNothing() throws Exception {
    Owner owner = enabledOwner();
    Signed browser = browserSignIn(owner);
    var authenticator = addPasskey(owner, browser, "Key");
    // Creation options got with a code before the switch went on cannot add a passkey after it.
    JsonNode creation = body(send(browserPost(ApiPaths.ACCOUNT_PASSKEYS_OPTIONS, browser,
      json().put("password", PASSWORD).put("code", nextCode(owner))))).path("options");
    turnOn(browser, authenticator);
    var late = send(browserPost(ApiPaths.ACCOUNT_PASSKEYS, browser,
      json().put("name", "Late").put("credential", authenticator().register(creation))));
    assertThat(body(late).path("code").asText()).isEqualTo("PASSKEY_INVALID");
    // A wrong recovery code leaves the switch on and every code unused.
    var wrong = send(browserPost(ApiPaths.ACCOUNT_PASSKEYS_REQUIRED, browser,
      json().put("required", false).put("password", PASSWORD).put("recoveryCode", "AAAA-BBBB-CCCC-DDDD")));
    assertThat(wrong.getStatus()).isEqualTo(403);
    assertThat(events("PASSKEY_REQUIRED_OFF", "REJECTED")).isPositive();
    JsonNode status = body(send(browserGet(ApiPaths.ACCOUNT_SECOND_FACTOR, browser)));
    assertThat(status.path("passkeyRequired").asBoolean()).isTrue();
    assertThat(status.path("recoveryCodesLeft").asInt()).isEqualTo(10);
    // A bearer session (signed in with a recovery code) cannot use a code either, and can turn two-step off with a
    // recovery code, which removes the passkeys.
    String challenge = challenge(owner);
    String token = body(send(bearerSecondStep(challenge, "recoveryCode", owner.recovery().get(1)))).path("token")
      .asText();
    var codes = send(post(ApiPaths.ACCOUNT_SECOND_FACTOR_RECOVERY_CODES).contentType("application/json")
      .header("Authorization", "Bearer " + token)
      .content(json().put("password", PASSWORD).put("code", nextCode(owner)).toString()));
    assertThat(body(codes).path("code").asText()).isEqualTo("SECOND_FACTOR_PASSKEY_REQUIRED");
    var disableCode = send(post(ApiPaths.ACCOUNT_SECOND_FACTOR_DISABLE).contentType("application/json")
      .header("Authorization", "Bearer " + token)
      .content(json().put("password", PASSWORD).put("code", nextCode(owner)).toString()));
    assertThat(body(disableCode).path("code").asText()).isEqualTo("SECOND_FACTOR_PASSKEY_REQUIRED");
    var disabled = send(post(ApiPaths.ACCOUNT_SECOND_FACTOR_DISABLE).contentType("application/json")
      .header("Authorization", "Bearer " + token)
      .content(json().put("password", PASSWORD).put("recoveryCode", owner.recovery().get(2)).toString()));
    assertThat(disabled.getStatus()).isEqualTo(200);
    assertThat(
      jdbc.queryForObject("SELECT COUNT(*) FROM account_passkeys WHERE owner_id = ?", Integer.class, owner.id()))
      .isZero();
  }

  @Test
  void passkeysLeftByAPreviousReleaseDoNotComeBack() throws Exception {
    // A previous release turned two-step sign-in off and left the passkey row; turning it on again starts with none.
    Owner owner = owner();
    jdbc.update("INSERT INTO account_passkeys (id,owner_id,credential_id,public_key,algorithm,sign_count,"
      + "backup_eligible,backed_up,uv_initialized,name,created_at) VALUES (?,?,?,?,-7,0,FALSE,FALSE,TRUE,'Old',"
      + "CURRENT_TIMESTAMP)", UUID.randomUUID(), owner.id(), new byte[16], new byte[77]);
    enable(owner);
    assertThat(
      jdbc.queryForObject("SELECT COUNT(*) FROM account_passkeys WHERE owner_id = ?", Integer.class, owner.id()))
      .isZero();
  }

  @Test
  void passkeysFromBeforeTwoStepWasTurnedOnAgainUnderAPreviousReleaseDoNotCount() throws Exception {
    Owner owner = enabledOwner();
    Signed browser = browserSignIn(owner);
    var authenticator = addPasskey(owner, browser, "Old");
    String old = body(send(browserGet(ApiPaths.ACCOUNT_PASSKEYS, browser))).path("passkeys").get(0).path("id").asText();
    assertThat(browserPassword(owner.email()).json().has("passkey")).isTrue();
    // A previous release turned two-step sign-in off and on again. It doesn't know the passkeys, so they stay.
    CLOCK.advance(60);
    // Its clock ran five seconds ahead of this one's.
    jdbc.update("UPDATE account_second_factor SET confirmed_at = ? WHERE owner_id = ?",
      CLOCK.instant().plusSeconds(5).atOffset(ZoneOffset.UTC), owner.id());
    assertThat(browserPassword(owner.email()).json().has("passkey")).as("not offered").isFalse();
    assertThat(body(send(browserGet(ApiPaths.ACCOUNT_SECOND_FACTOR, browser))).path("passkeys").asInt()).isZero();
    assertThat(body(send(browserGet(ApiPaths.ACCOUNT_PASSKEYS, browser))).path("passkeys")).isEmpty();
    var check = send(control(post(ApiPaths.BROWSER_PASSKEY_CHECK)).header("Cookie", browser.cookie())
      .header(BrowserCsrfComponents.HEADER, browser.csrf()).content(json().put("purpose", "unlock").toString()));
    assertThat(check.getStatus()).isEqualTo(409);
    assertThat(send(browserPost(rename(old), browser, json().put("name", "Mine"))).getStatus()).isEqualTo(404);
    assertThat(send(browserPost(remove(old), browser, json().put("password", PASSWORD))).getStatus()).isEqualTo(404);
    // A new passkey counts, alone, though this clock is still behind the time two-step sign-in was turned on.
    var added = addPasskey(owner, browser, "New");
    assertThat(browserPassword(owner.email()).json().path("passkey").path("allowCredentials").findValuesAsText("id"))
      .containsExactly(Base64.getUrlEncoder().withoutPadding().encodeToString(added.credentialId()))
      .doesNotContain(Base64.getUrlEncoder().withoutPadding().encodeToString(authenticator.credentialId()));
  }

  @Test
  void aPasskeyOpensTheCodeOfTheAccountStepsAgain() throws Exception {
    Owner owner = enabledOwner();
    Signed browser = browserSignIn(owner);
    var authenticator = addPasskey(owner, browser, "Laptop");
    for (int i = 0; i < 5; i++)
      assertThat(unlock(browser,
        json().put("currentPassword", PASSWORD).put("code",
          TotpCodes.at(owner.secret(), CLOCK.instant().plusSeconds(3600))))
        .getContentAsString()).isEqualTo("{\"error\":\"browser_code_incorrect\"}");
    assertThat(
      unlock(browser, json().put("currentPassword", PASSWORD).put("code", nextCode(owner))).getContentAsString())
      .isEqualTo("{\"error\":\"browser_codes_closed\"}");
    assertThat(unlock(browser,
      json().put("currentPassword", PASSWORD).put("passkey", authenticator.sign(check(browser, "unlock")))).getStatus())
      .isEqualTo(204);
    assertThat(unlock(browser, json().put("currentPassword", PASSWORD).put("code", nextCode(owner))).getStatus())
      .isEqualTo(204);
  }

  @Test
  void theBearerTransportNeverTakesAPasskey() throws Exception {
    Owner owner = enabledOwner();
    Signed browser = browserSignIn(owner);
    var authenticator = addPasskey(owner, browser, "Key");
    BrowserStart start = browserPassword(owner.email());
    String response = authenticator.sign(start.json().path("passkey"));
    byte[] digest = dev.keynest.manager.auth.secondfactor.SecondFactorService.challengeDigest(start.challenge())
      .orElseThrow();
    var verdict = new org.springframework.transaction.support.TransactionTemplate(transactions)
      .execute(status -> secondFactors.verifyChallenge(digest, users.findById(owner.id()).orElseThrow(),
        dev.keynest.manager.auth.SessionTransport.BEARER,
        new dev.keynest.manager.auth.secondfactor.SecondFactorService.Proof(null, null, response)));
    assertThat(verdict).isEqualTo(dev.keynest.manager.auth.secondfactor.SecondFactorService.Verdict.REFUSED);
    // Not a guess: nothing spent, and the right route still takes the same response.
    assertThat(attemptsLeft(owner)).isEqualTo(5);
    assertThat(send(browserFinish(start, "passkey", response)).getStatus()).isEqualTo(200);
  }

  // ---- account routes --------------------------------------------------------------------------------------------

  @Test
  void accountRoutesRefuseBadInputDuplicatesAndOtherOwners() throws Exception {
    Owner owner = enabledOwner();
    Signed browser = browserSignIn(owner);
    var authenticator = addPasskey(owner, browser, "Key");
    String id = body(send(browserGet(ApiPaths.ACCOUNT_PASSKEYS, browser))).path("passkeys").get(0).path("id").asText();
    // The same authenticator again.
    JsonNode creation = body(send(browserPost(ApiPaths.ACCOUNT_PASSKEYS_OPTIONS, browser,
      json().put("password", PASSWORD).put("code", nextCode(owner))))).path("options");
    assertThat(creation.path("excludeCredentials")).hasSize(1);
    var duplicate = send(browserPost(ApiPaths.ACCOUNT_PASSKEYS, browser,
      json().put("name", "Again").put("credential", authenticator.register(creation))));
    assertThat(duplicate.getStatus()).isEqualTo(409);
    assertThat(body(duplicate).path("code").asText()).isEqualTo("PASSKEY_ALREADY_ADDED");
    // A registration without creation options from this session.
    var unasked = send(browserPost(ApiPaths.ACCOUNT_PASSKEYS, browser,
      json().put("name", "Unasked").put("credential", authenticator().register(creation))));
    assertThat(body(unasked).path("code").asText()).isEqualTo("PASSKEY_INVALID");
    // Names.
    var renamed = send(browserPost(rename(id), browser, json().put("name", " Phone ")));
    assertThat(body(renamed).path("name").asText()).isEqualTo("Phone");
    assertThat(events("PASSKEY_RENAME", "SUCCESS")).isPositive();
    for (String bad : List.of("", "   ", "x".repeat(65), "tab\there"))
      assertThat(send(browserPost(rename(id), browser, json().put("name", bad))).getStatus()).as(bad).isEqualTo(400);
    // Another owner cannot see, rename or remove it.
    Owner other = enabledOwner();
    Signed otherBrowser = browserSignIn(other);
    assertThat(send(browserPost(rename(id), otherBrowser, json().put("name", "Mine"))).getStatus()).isEqualTo(404);
    assertThat(send(browserPost(remove(id), otherBrowser, json().put("password", PASSWORD))).getStatus())
      .isEqualTo(404);
    assertThat(send(browserPost(rename("not-a-uuid"), browser, json().put("name", "x"))).getStatus()).isEqualTo(404);
    // Removing needs the password.
    var wrong = send(browserPost(remove(id), browser, json().put("password", "Not the passphrase!42")));
    assertThat(wrong.getStatus()).isEqualTo(403);
    // The check refuses an unknown step and a request without CSRF.
    assertThat(send(control(post(ApiPaths.BROWSER_PASSKEY_CHECK)).header("Cookie", browser.cookie())
      .header(BrowserCsrfComponents.HEADER, browser.csrf()).content(json().put("purpose", "sign-in").toString()))
      .getStatus()).isEqualTo(400);
    assertThat(send(control(post(ApiPaths.BROWSER_PASSKEY_CHECK)).header("Cookie", browser.cookie())
      .content(json().put("purpose", "unlock").toString())).getStatus()).isEqualTo(403);
    // An owner with no passkey has nothing to check.
    assertThat(send(control(post(ApiPaths.BROWSER_PASSKEY_CHECK)).header("Cookie", otherBrowser.cookie())
      .header(BrowserCsrfComponents.HEADER, otherBrowser.csrf()).content(json().put("purpose", "unlock").toString()))
      .getStatus()).isEqualTo(409);
    // Bearer sessions cannot use the passkey routes.
    var bearer = send(get(ApiPaths.ACCOUNT_PASSKEYS).header("Authorization", "Bearer " + owner.token()));
    assertThat(bearer.getStatus()).isEqualTo(403);
    assertThat(body(bearer).path("code").asText()).isEqualTo("PASSKEY_BROWSER_SESSION_REQUIRED");
    var bearerProof = send(post(ApiPaths.ACCOUNT_SECOND_FACTOR_RECOVERY_CODES).contentType("application/json")
      .header("Authorization", "Bearer " + owner.token())
      .content(json().put("password", PASSWORD).put("passkey", "{}").toString()));
    assertThat(bearerProof.getStatus()).isEqualTo(400);
    // Without two-step sign-in there are no passkeys to add.
    Owner plain = owner();
    Signed plainBrowser = browserSignInPasswordOnly(plain.email());
    var notOn = send(browserPost(ApiPaths.ACCOUNT_PASSKEYS_OPTIONS, plainBrowser,
      json().put("password", PASSWORD).put("code", "123456")));
    assertThat(body(notOn).path("code").asText()).isEqualTo("SECOND_FACTOR_NOT_ON");
  }

  @Test
  void tenPasskeysAtMost() throws Exception {
    Owner owner = enabledOwner();
    Signed browser = browserSignIn(owner);
    for (int i = 0; i < 10; i++)
      addPasskey(owner, browser, "Key " + i);
    var eleventh = send(browserPost(ApiPaths.ACCOUNT_PASSKEYS_OPTIONS, browser,
      json().put("password", PASSWORD).put("code", nextCode(owner))));
    assertThat(eleventh.getStatus()).isEqualTo(409);
    assertThat(body(eleventh).path("code").asText()).isEqualTo("PASSKEY_LIMIT");
  }

  // ---- helpers ---------------------------------------------------------------------------------------------------

  record Owner(UUID id, String email, String secret, String token, List<String> recovery) {
  }

  private record Signed(String cookie, String csrf) {
  }

  private record BrowserStart(String bootCookie, String csrf, String challenge, JsonNode json) {
  }

  private static TestAuthenticator authenticator() {
    return new TestAuthenticator(ORIGIN, RP_ID);
  }

  private TestAuthenticator addPasskey(Owner owner, Signed browser, String name) throws Exception {
    return addPasskey(owner, browser, name, authenticator());
  }

  private TestAuthenticator addPasskey(Owner owner, Signed browser, String name, TestAuthenticator authenticator)
    throws Exception {
    var options = send(browserPost(ApiPaths.ACCOUNT_PASSKEYS_OPTIONS, browser,
      json().put("password", PASSWORD).put("code", nextCode(owner))));
    assertThat(options.getStatus()).isEqualTo(200);
    var added = send(browserPost(ApiPaths.ACCOUNT_PASSKEYS, browser,
      json().put("name", name).put("credential", authenticator.register(body(options).path("options")))));
    assertThat(added.getStatus()).isEqualTo(200);
    return authenticator;
  }

  private void turnOn(Signed browser, TestAuthenticator authenticator) throws Exception {
    var on = send(browserPost(ApiPaths.ACCOUNT_PASSKEYS_REQUIRED, browser, json().put("required", true)
      .put("password", PASSWORD).put("passkey", authenticator.sign(check(browser, "required")))));
    assertThat(on.getStatus()).isEqualTo(200);
  }

  private JsonNode check(Signed browser, String purpose) throws Exception {
    var answer = send(control(post(ApiPaths.BROWSER_PASSKEY_CHECK)).header("Cookie", browser.cookie())
      .header(BrowserCsrfComponents.HEADER, browser.csrf()).content(json().put("purpose", purpose).toString()));
    assertThat(answer.getStatus()).isEqualTo(200);
    assertThat(answer.getHeader("Cache-Control")).contains("no-store");
    return body(answer).path("passkey");
  }

  private MockHttpServletResponse unlock(Signed browser, ObjectNode content) throws Exception {
    return send(control(post(ApiPaths.BROWSER_UNLOCK)).header("Cookie", browser.cookie())
      .header(BrowserCsrfComponents.HEADER, browser.csrf()).content(content.toString()));
  }

  private int attemptsLeft(Owner owner) {
    return jdbc.queryForObject("SELECT attempts_left FROM second_factor_challenges WHERE owner_id = ? "
      + "ORDER BY expires_at DESC FETCH FIRST 1 ROWS ONLY", Integer.class, owner.id());
  }

  /** The next 30-second step's code: each step's code is accepted once. */
  private static String nextCode(Owner owner) {
    CLOCK.advance(30);
    return TotpCodes.at(owner.secret(), CLOCK.instant());
  }

  private Owner owner() {
    UUID id = UUID.randomUUID();
    String email = "passkey-" + id + "@example.invalid";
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

  private String challenge(Owner owner) throws Exception {
    var answer = send(post(ApiPaths.AUTH_LOGIN).contentType("application/json")
      .content(json().put("email", owner.email()).put("password", PASSWORD).toString()));
    assertThat(body(answer).path("secondFactorRequired").asBoolean()).isTrue();
    return body(answer).path("challenge").asText();
  }

  private static MockHttpServletRequestBuilder bearerSecondStep(String challenge, String field, String value) {
    return post(ApiPaths.AUTH_LOGIN_SECOND_FACTOR).contentType("application/json")
      .content(json().put("challenge", challenge).put(field, value).toString());
  }

  private int me(String token) throws Exception {
    return send(post(ApiPaths.AUTH_ME).header("Authorization", "Bearer " + token)).getStatus();
  }

  /** A browser session for an owner with two-step sign-in on, finished with a code. */
  private Signed browserSignIn(Owner owner) throws Exception {
    BrowserStart start = browserPassword(owner.email());
    var signedIn = send(browserFinish(start, "code", nextCode(owner)));
    assertThat(signedIn.getStatus()).isEqualTo(200);
    return signed(signedIn);
  }

  private Signed browserSignInPasswordOnly(String email) throws Exception {
    var boot = send(control(post(ApiPaths.BROWSER_BOOTSTRAP)).content("{}"));
    String bootCookie = BrowserCredentialParser.BOOTSTRAP_COOKIE + "="
      + cookie(boot, BrowserCredentialParser.BOOTSTRAP_COOKIE);
    var login = send(control(post(ApiPaths.BROWSER_LOGIN)).header("Cookie", bootCookie)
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
    assertThat(answer.getStatus()).isEqualTo(200);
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

  private static String rename(String id) {
    return ApiPaths.ACCOUNT_PASSKEYS + "/" + id + "/rename";
  }

  private static String remove(String id) {
    return ApiPaths.ACCOUNT_PASSKEYS + "/" + id + "/remove";
  }

  private static ObjectNode json() {
    return JSON.createObjectNode();
  }

  private long events(String action, String outcome) throws InterruptedException {
    long found = 0;
    for (int i = 0; i < 50 && found == 0; i++) {
      found = jdbc.queryForObject("SELECT COUNT(*) FROM security_events WHERE action = ? AND outcome = ?", Long.class,
        action, outcome);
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

  private static String cookie(MockHttpServletResponse response, String name) {
    for (String header : response.getHeaders("Set-Cookie")) {
      Matcher match = COOKIE.matcher(header);
      if (match.find() && match.group(1).equals(name) && !match.group(2).isEmpty())
        return match.group(2);
    }
    return null;
  }
}
