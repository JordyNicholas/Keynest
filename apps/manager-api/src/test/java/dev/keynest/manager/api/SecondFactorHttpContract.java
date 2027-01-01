package dev.keynest.manager.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.keynest.manager.auth.SessionTransport;
import dev.keynest.manager.auth.UserAccountRepository;
import dev.keynest.manager.auth.secondfactor.SecondFactorService;
import dev.keynest.manager.auth.secondfactor.TotpCodes;
import dev.keynest.manager.http.ApiPaths;
import dev.keynest.manager.security.PasswordHashingService;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * ADR-0029 build step 1 over HTTP, on H2 and PostgreSQL: setup and confirm for bearer and browser sessions, the
 * two-step bearer sign-in, recovery codes, turning it off, and the refusals of §9 (replay, wrong route, password
 * changed, expired and used-up challenges, used recovery codes). The clock is the test's, so codes are exact.
 */
@SpringBootTest(properties = {"keynest.rate-limit.enabled=false", "keynest.second-factor.setup-enabled=true",
  "keynest.login-throttle.failure-limit=7", "keynest.browser-session.enabled=true",
  "keynest.browser-session.origin=https://keynest.example"})
@AutoConfigureMockMvc
abstract class SecondFactorHttpContract {
  private static final String ORIGIN = "https://keynest.example";
  private static final String PASSWORD = "Synthetic second factor passphrase!42";
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final Pattern COOKIE = Pattern.compile("^(__Host-keynest-(?:session|bootstrap))=([A-Za-z0-9_-]*)");
  static final MutableClock CLOCK = new MutableClock();

  @TestBean(name = "vaultQueryClock", methodName = "testClock")
  Clock clock;
  @Autowired
  MockMvc http;
  @Autowired
  JdbcTemplate jdbc;
  @Autowired
  PasswordHashingService passwords;
  @Autowired
  SecondFactorService secondFactors;
  @Autowired
  UserAccountRepository users;
  @Autowired
  PlatformTransactionManager transactions;

  private String client;

  static Clock testClock() {
    return CLOCK;
  }

  @BeforeEach
  void client() {
    client = "10.77." + java.util.concurrent.ThreadLocalRandom.current().nextInt(256) + "."
      + java.util.concurrent.ThreadLocalRandom.current().nextInt(1, 255);
    // Start each test in the middle of a fresh 30-second step, ahead of anything an earlier test used.
    CLOCK.advance(120);
    CLOCK.toMidStep();
  }

  // ---- bearer ----------------------------------------------------------------------------------------------------

  @Test
  void bearerSetupThenTwoStepSignIn() throws Exception {
    Owner owner = owner();
    String acting = bearerLogin(owner.email());
    String other = bearerLogin(owner.email());
    JsonNode status = body(send(get(ApiPaths.ACCOUNT_SECOND_FACTOR).header("Authorization", bearer(acting))));
    assertThat(status.path("enabled").asBoolean()).isFalse();
    assertThat(status.path("setupAvailable").asBoolean()).isTrue();

    var setup = send(bearerPost(ApiPaths.ACCOUNT_SECOND_FACTOR_SETUP, acting, "{\"password\":\"" + PASSWORD + "\"}"));
    assertThat(setup.getStatus()).isEqualTo(200);
    assertThat(setup.getHeader("Cache-Control")).contains("no-store");
    String secret = body(setup).path("secret").asText();
    assertThat(secret).matches("[A-Z2-7]{32}");
    assertThat(body(setup).path("otpauthUri").asText()).startsWith("otpauth://totp/Keynest:")
      .contains("secret=" + secret).contains("issuer=Keynest").contains("digits=6").contains("period=30");
    // The database holds only the sealed secret.
    byte[] stored = jdbc.queryForObject("SELECT sealed_secret FROM account_second_factor WHERE owner_id = ?",
      byte[].class, owner.id());
    assertThat(new String(stored, java.nio.charset.StandardCharsets.ISO_8859_1)).doesNotContain(secret);
    // Not on yet: sign-in still takes the password alone.
    assertThat(body(login(owner.email(), PASSWORD)).has("token")).isTrue();

    var confirm = send(bearerPost(ApiPaths.ACCOUNT_SECOND_FACTOR_CONFIRM, acting, codeBody(code(secret))));
    assertThat(confirm.getStatus()).isEqualTo(200);
    assertThat(confirm.getHeader("Cache-Control")).contains("no-store");
    List<String> recovery = recoveryCodes(body(confirm));
    assertThat(recovery).hasSize(10).allMatch(c -> c.matches("[A-HJ-NP-Z2-9]{4}(-[A-HJ-NP-Z2-9]{4}){3}"));
    // Other sessions signed in with the password alone are gone; the acting one stays.
    assertThat(me(other)).isEqualTo(401);
    assertThat(me(acting)).isEqualTo(200);
    status = body(send(get(ApiPaths.ACCOUNT_SECOND_FACTOR).header("Authorization", bearer(acting))));
    assertThat(status.path("enabled").asBoolean()).isTrue();
    assertThat(status.path("recoveryCodesLeft").asInt()).isEqualTo(10);

    int sessionsBefore = sessions(owner.id());
    var password = login(owner.email(), PASSWORD);
    assertThat(password.getStatus()).isEqualTo(200);
    JsonNode challenge = body(password);
    assertThat(challenge.path("secondFactorRequired").asBoolean()).isTrue();
    assertThat(challenge.has("token")).isFalse();
    assertThat(challenge.path("challenge").asText()).matches("[A-Za-z0-9_-]{43}");
    assertThat(sessions(owner.id())).isEqualTo(sessionsBefore);
    // Only a digest of the challenge is stored.
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM second_factor_challenges WHERE owner_id = ?", Integer.class,
      owner.id())).isEqualTo(1);

    CLOCK.advance(30);
    var signedIn = secondStep(challenge.path("challenge").asText(), "code", code(secret));
    assertThat(signedIn.getStatus()).isEqualTo(200);
    assertThat(signedIn.getHeader("Cache-Control")).contains("no-store");
    assertThat(me(body(signedIn).path("token").asText())).isEqualTo(200);
    assertThat(sessions(owner.id())).isEqualTo(sessionsBefore + 1);
    // The challenge is used up.
    assertThat(secondStep(challenge.path("challenge").asText(), "code", code(secret)).getStatus()).isEqualTo(401);
    assertThat(events("SECOND_FACTOR_SETUP", "SUCCESS")).isPositive();
    assertThat(events("SECOND_FACTOR_ENABLE", "SUCCESS")).isPositive();
    assertThat(events("AUTH_SECOND_FACTOR", "SUCCESS")).isPositive();
  }

  @Test
  void aWrongPasswordGetsNoChallenge() throws Exception {
    Owner owner = enabledOwner();
    var refused = login(owner.email(), "Not the passphrase at all!42");
    assertThat(refused.getStatus()).isEqualTo(401);
    assertThat(refused.getContentAsString()).doesNotContain("challenge");
    assertThat(challenges(owner.id())).isZero();
  }

  @Test
  void theCodeOfTheLastAcceptedStepIsRefused() throws Exception {
    Owner owner = enabledOwner();
    // Confirm accepted this step's code; it cannot sign in again.
    String challenge = challenge(owner);
    assertThat(secondStep(challenge, "code", code(owner.secret())).getStatus()).isEqualTo(401);
    CLOCK.advance(30);
    assertThat(secondStep(challenge, "code", code(owner.secret())).getStatus()).isEqualTo(200);
    // And the step just used is refused on a new challenge.
    assertThat(secondStep(challenge(owner), "code", code(owner.secret())).getStatus()).isEqualTo(401);
  }

  @Test
  void codesOutsideTheWindowAreRefused() throws Exception {
    Owner owner = enabledOwner();
    CLOCK.advance(90);
    String challenge = challenge(owner);
    String old = TotpCodes.at(owner.secret(), CLOCK.instant().minusSeconds(60));
    String future = TotpCodes.at(owner.secret(), CLOCK.instant().plusSeconds(60));
    assertThat(secondStep(challenge, "code", old).getStatus()).isEqualTo(401);
    assertThat(secondStep(challenge, "code", future).getStatus()).isEqualTo(401);
    assertThat(
      secondStep(challenge, "code", TotpCodes.at(owner.secret(), CLOCK.instant().minusSeconds(30))).getStatus())
      .isEqualTo(200);
  }

  @Test
  void fiveWrongCodesEndTheChallenge() throws Exception {
    Owner owner = enabledOwner();
    CLOCK.advance(30);
    String challenge = challenge(owner);
    String right = code(owner.secret());
    String wrong = right.equals("000000") ? "111111" : "000000";
    for (int i = 0; i < 5; i++)
      assertThat(secondStep(challenge, "code", wrong).getStatus()).isEqualTo(401);
    assertThat(challenges(owner.id())).isZero();
    assertThat(secondStep(challenge, "code", right).getStatus()).isEqualTo(401);
    assertThat(events("AUTH_SECOND_FACTOR", "REJECTED")).isPositive();
  }

  @Test
  void anExpiredChallengeIsRefusedAndRemoved() throws Exception {
    Owner owner = enabledOwner();
    String challenge = challenge(owner);
    CLOCK.advance(5 * 60 + 1);
    assertThat(secondStep(challenge, "code", code(owner.secret())).getStatus()).isEqualTo(401);
    assertThat(challenges(owner.id())).isZero();
  }

  @Test
  void aPasswordChangeEndsTheChallenge() throws Exception {
    Owner owner = enabledOwner();
    String challenge = challenge(owner);
    jdbc.update("UPDATE users SET password_hash = ? WHERE id = ?",
      passwords.hash(PasswordHashingService.Work.startup(), "Another synthetic passphrase!42"), owner.id());
    CLOCK.advance(30);
    assertThat(secondStep(challenge, "code", code(owner.secret())).getStatus()).isEqualTo(401);
    assertThat(challenges(owner.id())).isZero();
  }

  @Test
  void aBearerChallengeCannotFinishABrowserSignIn() throws Exception {
    Owner owner = enabledOwner();
    String challenge = challenge(owner);
    CLOCK.advance(30);
    byte[] digest = SecondFactorService.challengeDigest(challenge).orElseThrow();
    var verdict = new TransactionTemplate(transactions)
      .execute(status -> secondFactors.verifyChallenge(digest, users.findById(owner.id()).orElseThrow(),
        SessionTransport.BROWSER_COOKIE, new SecondFactorService.Proof(code(owner.secret()), null, null)));
    assertThat(verdict).isEqualTo(SecondFactorService.Verdict.REFUSED);
    // Not a guess: the challenge keeps its attempts for its own route.
    assertThat(jdbc.queryForObject("SELECT attempts_left FROM second_factor_challenges WHERE owner_id = ?",
      Integer.class, owner.id())).isEqualTo(5);
    assertThat(secondStep(challenge, "code", code(owner.secret())).getStatus()).isEqualTo(200);
  }

  @Test
  void malformedSecondStepsAreRefusedWithoutDetail() throws Exception {
    Owner owner = enabledOwner();
    String challenge = challenge(owner);
    assertThat(send(post(ApiPaths.AUTH_LOGIN_SECOND_FACTOR).contentType("application/json")
      .content("{\"challenge\":\"" + challenge + "\"}")).getStatus()).isEqualTo(400);
    assertThat(send(post(ApiPaths.AUTH_LOGIN_SECOND_FACTOR).contentType("application/json")
      .content("{\"challenge\":\"" + challenge + "\",\"code\":\"123456\",\"recoveryCode\":\"ABCD-EFGH-JKMN-PQRS\"}"))
      .getStatus()).isEqualTo(400);
    assertThat(send(post(ApiPaths.AUTH_LOGIN_SECOND_FACTOR).contentType("application/json")
      .content("{\"challenge\":\"" + challenge + "\",\"code\":\"123456\",\"extra\":\"x\"}")).getStatus())
      .isEqualTo(400);
    assertThat(secondStep("not-a-challenge", "code", "123456").getStatus()).isEqualTo(401);
    assertThat(secondStep(UUID.randomUUID().toString().repeat(2).substring(0, 43).replace('-', '_'), "code", "123456")
      .getStatus()).isEqualTo(401);
    // None of those spent an attempt of the real challenge.
    assertThat(jdbc.queryForObject("SELECT attempts_left FROM second_factor_challenges WHERE owner_id = ?",
      Integer.class, owner.id())).isEqualTo(5);
  }

  @Test
  void aRecoveryCodeSignsInOnce() throws Exception {
    Owner owner = enabledOwner();
    String typed = owner.recovery().get(3).toLowerCase(java.util.Locale.ROOT).replace("-", " ");
    var signedIn = secondStep(challenge(owner), "recoveryCode", typed);
    assertThat(signedIn.getStatus()).isEqualTo(200);
    assertThat(events("AUTH_SECOND_FACTOR_RECOVERY_CODE", "SUCCESS")).isPositive();
    assertThat(ownEvents(owner, "AUTH_SECOND_FACTOR_RECOVERY_CODE")).containsExactly("SUCCESS");
    String token = body(signedIn).path("token").asText();
    assertThat(body(send(get(ApiPaths.ACCOUNT_SECOND_FACTOR).header("Authorization", bearer(token))))
      .path("recoveryCodesLeft").asInt()).isEqualTo(9);
    assertThat(secondStep(challenge(owner), "recoveryCode", owner.recovery().get(3)).getStatus()).isEqualTo(401);
  }

  @Test
  void wrongCodesSpendTheSameSignInBudgetAsWrongPasswords() throws Exception {
    // The budget allows 7 failures here: five wrong codes on one challenge, then two more on the next, and the eighth
    // guess is refused before the code is even checked. No wrong password was sent.
    Owner owner = enabledOwner();
    CLOCK.advance(30);
    String right = code(owner.secret());
    String wrong = right.equals("000000") ? "111111" : "000000";
    String first = challenge(owner);
    for (int i = 0; i < 5; i++)
      assertThat(secondStep(first, "code", wrong).getStatus()).isEqualTo(401);
    String second = challenge(owner);
    assertThat(secondStep(second, "code", wrong).getStatus()).isEqualTo(401);
    assertThat(secondStep(second, "code", wrong).getStatus()).isEqualTo(401);
    var limited = secondStep(second, "code", wrong);
    assertThat(limited.getStatus()).isEqualTo(429);
    assertThat(body(limited).path("code").asText()).isEqualTo("RATE_LIMITED");
    // The right code is refused too while the budget is spent, and the challenge keeps its remaining attempts.
    assertThat(secondStep(second, "code", right).getStatus()).isEqualTo(429);
    assertThat(jdbc.queryForObject("SELECT attempts_left FROM second_factor_challenges WHERE owner_id = ?",
      Integer.class, owner.id())).isEqualTo(3);
    // So is the password step for the same account.
    assertThat(login(owner.email(), PASSWORD).getStatus()).isEqualTo(429);
  }

  @Test
  void oneRecoveryCodeUsedTwiceAtOnceSignsInOnce() throws Exception {
    Owner owner = enabledOwner();
    String recovery = owner.recovery().get(5);
    List<String> challenges = List.of(challenge(owner), challenge(owner));
    var start = new java.util.concurrent.CountDownLatch(1);
    var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
    try {
      List<java.util.concurrent.Future<Integer>> results = new ArrayList<>();
      for (String challenge : challenges)
        results.add(pool.submit(() -> {
          start.await();
          return secondStep(challenge, "recoveryCode", recovery).getStatus();
        }));
      start.countDown();
      List<Integer> statuses = new ArrayList<>();
      for (var result : results)
        statuses.add(result.get(30, java.util.concurrent.TimeUnit.SECONDS));
      // One signs in. The other is refused: as a used code (401), or by the sign-in limiter, which holds one attempt per
      // account and client at a time (429).
      assertThat(statuses).containsOnlyOnce(200);
      assertThat(statuses).filteredOn(status -> status != 200).singleElement().isIn(401, 429);
    } finally {
      pool.shutdownNow();
    }
    assertThat(
      jdbc.queryForObject("SELECT COUNT(*) FROM account_recovery_codes WHERE owner_id = ? AND used_at IS NOT NULL",
        Integer.class, owner.id()))
      .isOne();
  }

  @Test
  void aPasswordChangeOrSignOutEverywhereEndsOpenChallenges() throws Exception {
    Owner owner = enabledOwner();
    challenge(owner);
    assertThat(challenges(owner.id())).isOne();
    assertThat(
      send(post(ApiPaths.AUTH_LOGOUT_ALL).contentType("application/json").header("Authorization", bearer(owner.token()))
        .content("{\"accountPassword\":\"" + PASSWORD + "\"}")).getStatus())
      .isEqualTo(200);
    assertThat(challenges(owner.id())).isZero();
  }

  @Test
  void newRecoveryCodesNeedThePasswordAndACodeAndReplaceTheOldOnes() throws Exception {
    Owner owner = enabledOwner();
    CLOCK.advance(30);
    assertThat(send(bearerPost(ApiPaths.ACCOUNT_SECOND_FACTOR_RECOVERY_CODES, owner.token(),
      "{\"password\":\"wrong passphrase\",\"code\":\"" + code(owner.secret()) + "\"}")).getStatus()).isEqualTo(403);
    var refused = send(bearerPost(ApiPaths.ACCOUNT_SECOND_FACTOR_RECOVERY_CODES, owner.token(),
      "{\"password\":\"" + PASSWORD + "\",\"code\":\"000000\"}"));
    assertThat(refused.getStatus()).isEqualTo(code(owner.secret()).equals("000000") ? 200 : 403);
    var issued = send(bearerPost(ApiPaths.ACCOUNT_SECOND_FACTOR_RECOVERY_CODES, owner.token(),
      "{\"password\":\"" + PASSWORD + "\",\"code\":\"" + code(owner.secret()) + "\"}"));
    assertThat(issued.getStatus()).isEqualTo(200);
    List<String> fresh = recoveryCodes(body(issued));
    assertThat(fresh).hasSize(10).doesNotContainAnyElementsOf(owner.recovery());
    assertThat(secondStep(challenge(owner), "recoveryCode", owner.recovery().get(0)).getStatus()).isEqualTo(401);
    assertThat(secondStep(challenge(owner), "recoveryCode", fresh.get(0)).getStatus()).isEqualTo(200);
    assertThat(events("SECOND_FACTOR_RECOVERY_CODES", "SUCCESS")).isPositive();
  }

  @Test
  void turningItOffNeedsThePasswordAndACodeAndKeepsSessions() throws Exception {
    Owner owner = enabledOwner();
    assertThat(
      send(bearerPost(ApiPaths.ACCOUNT_SECOND_FACTOR_DISABLE, owner.token(), "{\"password\":\"" + PASSWORD + "\"}"))
        .getStatus())
      .isEqualTo(400);
    assertThat(send(bearerPost(ApiPaths.ACCOUNT_SECOND_FACTOR_DISABLE, owner.token(),
      "{\"password\":\"wrong passphrase\",\"recoveryCode\":\"" + owner.recovery().get(0) + "\"}")).getStatus())
      .isEqualTo(403);
    var off = send(bearerPost(ApiPaths.ACCOUNT_SECOND_FACTOR_DISABLE, owner.token(),
      "{\"password\":\"" + PASSWORD + "\",\"recoveryCode\":\"" + owner.recovery().get(0) + "\"}"));
    assertThat(off.getStatus()).isEqualTo(200);
    assertThat(me(owner.token())).isEqualTo(200);
    assertThat(
      jdbc.queryForObject("SELECT COUNT(*) FROM account_second_factor WHERE owner_id = ?", Integer.class, owner.id()))
      .isZero();
    assertThat(
      jdbc.queryForObject("SELECT COUNT(*) FROM account_recovery_codes WHERE owner_id = ?", Integer.class, owner.id()))
      .isZero();
    assertThat(body(login(owner.email(), PASSWORD)).has("token")).isTrue();
    assertThat(send(bearerPost(ApiPaths.ACCOUNT_SECOND_FACTOR_DISABLE, owner.token(),
      "{\"password\":\"" + PASSWORD + "\",\"code\":\"123456\"}")).getStatus()).isEqualTo(409);
    assertThat(events("SECOND_FACTOR_DISABLE", "SUCCESS")).isPositive();
  }

  @Test
  void setupIsRefusedWhileOnAndConfirmNeedsAFreshPendingSecret() throws Exception {
    Owner owner = enabledOwner();
    assertThat(
      send(bearerPost(ApiPaths.ACCOUNT_SECOND_FACTOR_SETUP, owner.token(), "{\"password\":\"" + PASSWORD + "\"}"))
        .getStatus())
      .isEqualTo(409);

    Owner fresh = owner();
    String token = bearerLogin(fresh.email());
    assertThat(send(bearerPost(ApiPaths.ACCOUNT_SECOND_FACTOR_CONFIRM, token, codeBody("123456"))).getStatus())
      .isEqualTo(409);
    assertThat(
      send(bearerPost(ApiPaths.ACCOUNT_SECOND_FACTOR_SETUP, token, "{\"password\":\"wrong passphrase\"}")).getStatus())
      .isEqualTo(403);
    var setup = send(bearerPost(ApiPaths.ACCOUNT_SECOND_FACTOR_SETUP, token, "{\"password\":\"" + PASSWORD + "\"}"));
    String secret = body(setup).path("secret").asText();
    CLOCK.advance(10 * 60 + 1);
    assertThat(send(bearerPost(ApiPaths.ACCOUNT_SECOND_FACTOR_CONFIRM, token, codeBody(code(secret)))).getStatus())
      .isEqualTo(409);
    assertThat(body(login(fresh.email(), PASSWORD)).has("token")).isTrue();
  }

  @Test
  void accountRoutesNeedASession() throws Exception {
    assertThat(send(get(ApiPaths.ACCOUNT_SECOND_FACTOR)).getStatus()).isEqualTo(401);
    assertThat(send(control(post(ApiPaths.ACCOUNT_SECOND_FACTOR_SETUP)).content("{\"password\":\"x\"}")).getStatus())
      .isEqualTo(401);
    assertThat(send(control(post(ApiPaths.ACCOUNT_SECOND_FACTOR_DISABLE)).content("{\"password\":\"x\"}")).getStatus())
      .isEqualTo(401);
  }

  // ---- browser ---------------------------------------------------------------------------------------------------

  @Test
  void browserSessionsTurnItOnAndBrowserSignInAsksForACode() throws Exception {
    Owner owner = owner();
    String bearerToken = bearerLogin(owner.email());
    Signed browser = browserSignIn(owner.email());
    var setup = send(browserPost(ApiPaths.ACCOUNT_SECOND_FACTOR_SETUP, browser, "{\"password\":\"" + PASSWORD + "\"}"));
    assertThat(setup.getStatus()).isEqualTo(200);
    String secret = body(setup).path("secret").asText();
    // A cookie without the CSRF header is refused and changes nothing.
    assertThat(send(post(ApiPaths.ACCOUNT_SECOND_FACTOR_CONFIRM).contentType("application/json")
      .header("Origin", ORIGIN).header("Cookie", browser.cookie()).content(codeBody(code(secret)))).getStatus())
      .isEqualTo(403);
    var confirm = send(browserPost(ApiPaths.ACCOUNT_SECOND_FACTOR_CONFIRM, browser, codeBody(code(secret))));
    assertThat(confirm.getStatus()).isEqualTo(200);
    assertThat(recoveryCodes(body(confirm))).hasSize(10);
    // Recovery codes and turning it off need the CSRF header on a cookie session too.
    assertThat(
      send(post(ApiPaths.ACCOUNT_SECOND_FACTOR_RECOVERY_CODES).contentType("application/json").header("Origin", ORIGIN)
        .header("Cookie", browser.cookie()).content("{\"password\":\"" + PASSWORD + "\",\"code\":\"123456\"}"))
        .getStatus())
      .isEqualTo(403);
    assertThat(
      send(post(ApiPaths.ACCOUNT_SECOND_FACTOR_DISABLE).contentType("application/json").header("Origin", ORIGIN)
        .header("Cookie", browser.cookie()).content("{\"password\":\"" + PASSWORD + "\",\"code\":\"123456\"}"))
        .getStatus())
      .isEqualTo(403);
    assertThat(
      jdbc.queryForObject("SELECT state FROM account_second_factor WHERE owner_id = ?", String.class, owner.id()))
      .isEqualTo("active");
    // The acting browser session stays; the bearer session made with the password alone is signed out.
    assertThat(send(get(ApiPaths.ACCOUNT_SECOND_FACTOR).header("Cookie", browser.cookie())
      .header(BrowserCsrfComponents.HEADER, browser.csrf())).getStatus()).isEqualTo(200);
    assertThat(me(bearerToken)).isEqualTo(401);

    // The password alone no longer signs the browser in: it answers with a challenge and keeps the bootstrap.
    int sessionsBefore = sessions(owner.id());
    BrowserStart start = browserPassword(owner.email());
    assertThat(cookie(start.answer(), BrowserCredentialParser.SESSION_COOKIE)).isNull();
    assertThat(sessions(owner.id())).isEqualTo(sessionsBefore);
    assertThat(challenges(owner.id())).isEqualTo(1);
    CLOCK.advance(30);
    var signedIn = send(browserCode(start, "code", code(secret)));
    assertThat(signedIn.getStatus()).isEqualTo(200);
    assertThat(cookie(signedIn, BrowserCredentialParser.SESSION_COOKIE)).isNotNull();
    assertThat(body(signedIn).path("csrf").asText()).isNotBlank();
    assertThat(sessions(owner.id())).isEqualTo(sessionsBefore + 1);
    assertThat(challenges(owner.id())).isZero();
    assertThat(events("AUTH_SECOND_FACTOR", "SUCCESS")).isPositive();
    // The bootstrap was spent with the challenge: neither can be used again.
    assertThat(send(browserCode(start, "code", code(secret))).getStatus()).isNotEqualTo(200);
  }

  @Test
  void aWrongBrowserCodeKeepsTheBootstrapForTheRightOne() throws Exception {
    Owner owner = enabledOwner();
    CLOCK.advance(30);
    String right = code(owner.secret());
    String wrong = right.equals("000000") ? "111111" : "000000";
    BrowserStart start = browserPassword(owner.email());
    var refused = send(browserCode(start, "code", wrong));
    assertThat(refused.getStatus()).isEqualTo(401);
    assertThat(cookie(refused, BrowserCredentialParser.SESSION_COOKIE)).isNull();
    assertThat(jdbc.queryForObject("SELECT attempts_left FROM second_factor_challenges WHERE owner_id = ?",
      Integer.class, owner.id())).isEqualTo(4);
    var signedIn = send(browserCode(start, "code", right));
    assertThat(signedIn.getStatus()).isEqualTo(200);
    assertThat(cookie(signedIn, BrowserCredentialParser.SESSION_COOKIE)).isNotNull();
  }

  @Test
  void aRecoveryCodeSignsTheBrowserInOnce() throws Exception {
    Owner owner = enabledOwner();
    String recovery = owner.recovery().get(2);
    var signedIn = send(browserCode(browserPassword(owner.email()), "recoveryCode", recovery));
    assertThat(signedIn.getStatus()).isEqualTo(200);
    assertThat(cookie(signedIn, BrowserCredentialParser.SESSION_COOKIE)).isNotNull();
    assertThat(events("AUTH_SECOND_FACTOR_RECOVERY_CODE", "SUCCESS")).isPositive();
    assertThat(send(browserCode(browserPassword(owner.email()), "recoveryCode", recovery)).getStatus()).isEqualTo(401);
  }

  @Test
  void browserAndBearerChallengesStayOnTheirOwnRoutes() throws Exception {
    Owner owner = enabledOwner();
    CLOCK.advance(30);
    // A bearer challenge sent to the browser route is refused and keeps its attempts.
    BrowserStart start = browserPassword(owner.email());
    String bearerChallenge = challenge(owner);
    var crossed = send(control(post(ApiPaths.BROWSER_LOGIN_SECOND_FACTOR)).header("Cookie", start.bootCookie())
      .header(BrowserCsrfComponents.HEADER, start.csrf())
      .content(JSON.createObjectNode().put("challenge", bearerChallenge).put("code", code(owner.secret())).toString()));
    assertThat(crossed.getStatus()).isEqualTo(401);
    assertThat(cookie(crossed, BrowserCredentialParser.SESSION_COOKIE)).isNull();
    // A browser challenge sent to the bearer route is refused too.
    assertThat(secondStep(start.challenge(), "code", code(owner.secret())).getStatus()).isEqualTo(401);
    assertThat(secondStep(bearerChallenge, "code", code(owner.secret())).getStatus()).isEqualTo(200);
  }

  @Test
  void theBrowserCodeStepNeedsTheBootstrapAndItsCsrfHeader() throws Exception {
    Owner owner = enabledOwner();
    CLOCK.advance(30);
    BrowserStart start = browserPassword(owner.email());
    String body = JSON.createObjectNode().put("challenge", start.challenge()).put("code", code(owner.secret()))
      .toString();
    // No CSRF header.
    assertThat(
      send(control(post(ApiPaths.BROWSER_LOGIN_SECOND_FACTOR)).header("Cookie", start.bootCookie()).content(body))
        .getStatus())
      .isEqualTo(403);
    // No bootstrap cookie.
    assertThat(send(control(post(ApiPaths.BROWSER_LOGIN_SECOND_FACTOR))
      .header(BrowserCsrfComponents.HEADER, start.csrf()).content(body)).getStatus()).isIn(401, 403);
    // A malformed body.
    var malformed = send(control(post(ApiPaths.BROWSER_LOGIN_SECOND_FACTOR)).header("Cookie", start.bootCookie())
      .header(BrowserCsrfComponents.HEADER, start.csrf())
      .content("{\"challenge\":\"" + start.challenge() + "\",\"code\":\"1\",\"recoveryCode\":\"x\"}"));
    assertThat(malformed.getStatus()).isEqualTo(400);
    assertThat(body(malformed).path("error").asText()).isEqualTo("invalid_second_factor_request");
    // None of those spent an attempt, and the right request still signs in.
    assertThat(jdbc.queryForObject("SELECT attempts_left FROM second_factor_challenges WHERE owner_id = ?",
      Integer.class, owner.id())).isEqualTo(5);
    assertThat(send(browserCode(start, "code", code(owner.secret()))).getStatus()).isEqualTo(200);
  }

  @Test
  void aSignedInBrowserCannotRunTheCodeStep() throws Exception {
    Owner owner = enabledOwner();
    CLOCK.advance(30);
    BrowserStart start = browserPassword(owner.email());
    var signedIn = send(browserCode(start, "code", code(owner.secret())));
    assertThat(signedIn.getStatus()).isEqualTo(200);
    Signed session = new Signed(
      BrowserCredentialParser.SESSION_COOKIE + "=" + cookie(signedIn, BrowserCredentialParser.SESSION_COOKIE),
      body(signedIn).path("csrf").asText());
    CLOCK.advance(30);
    BrowserStart other = browserPassword(owner.email());
    var refused = send(control(post(ApiPaths.BROWSER_LOGIN_SECOND_FACTOR)).header("Cookie", session.cookie())
      .header(BrowserCsrfComponents.HEADER, session.csrf()).content(
        JSON.createObjectNode().put("challenge", other.challenge()).put("code", code(owner.secret())).toString()));
    assertThat(refused.getStatus()).isEqualTo(409);
  }

  @Test
  void aBootstrapIssuedEarlierStillLastsTheWholeCodeStep() throws Exception {
    Owner owner = enabledOwner();
    var boot = send(control(post(ApiPaths.BROWSER_BOOTSTRAP)).content("{}"));
    String bootCookie = BrowserCredentialParser.BOOTSTRAP_COOKIE + "="
      + cookie(boot, BrowserCredentialParser.BOOTSTRAP_COOKIE);
    String csrf = body(boot).path("csrf").asText();
    // Four minutes later (discovery, then a slow sign-in) the password step renews the bootstrap and its cookie.
    CLOCK.advance(4 * 60);
    var answer = send(
      control(post(ApiPaths.BROWSER_LOGIN)).header("Cookie", bootCookie).header(BrowserCsrfComponents.HEADER, csrf)
        .content(JSON.createObjectNode().put("email", owner.email()).put("password", PASSWORD).toString()));
    assertThat(answer.getStatus()).isEqualTo(200);
    assertThat(answer.getHeaders("Set-Cookie")).anySatisfy(header -> assertThat(header).startsWith(bootCookie + ";")
      .contains("Max-Age=300").contains("HttpOnly").contains("Secure"));
    assertThat(cookie(answer, BrowserCredentialParser.SESSION_COOKIE)).isNull();
    var start = new BrowserStart(bootCookie, csrf, body(answer).path("challenge").asText(), answer);
    // Past the bootstrap's original five minutes, inside the challenge's.
    CLOCK.advance(2 * 60);
    var signedIn = send(browserCode(start, "code", code(owner.secret())));
    assertThat(signedIn.getStatus()).isEqualTo(200);
    assertThat(cookie(signedIn, BrowserCredentialParser.SESSION_COOKIE)).isNotNull();
  }

  @Test
  void anExpiredOrStaleBrowserChallengeIsRefused() throws Exception {
    Owner owner = enabledOwner();
    BrowserStart expired = browserPassword(owner.email());
    CLOCK.advance(5 * 60 + 1);
    // The password step renewed the bootstrap for the challenge's five minutes, so both are gone now; the bootstrap is
    // checked first, and the Web starts the sign-in again.
    var late = send(browserCode(expired, "code", code(owner.secret())));
    assertThat(late.getStatus()).isEqualTo(403);
    assertThat(cookie(late, BrowserCredentialParser.SESSION_COOKIE)).isNull();
    BrowserStart stale = browserPassword(owner.email());
    jdbc.update("UPDATE users SET password_hash = ? WHERE id = ?",
      passwords.hash(PasswordHashingService.Work.startup(), "Another synthetic passphrase!42"), owner.id());
    CLOCK.advance(30);
    var refused = send(browserCode(stale, "code", code(owner.secret())));
    assertThat(refused.getStatus()).isEqualTo(401);
    assertThat(cookie(refused, BrowserCredentialParser.SESSION_COOKIE)).isNull();
  }

  // ---- helpers ---------------------------------------------------------------------------------------------------

  /** ADR-0033 §2: with two-step sign-in on, unlocking reveals needs the password and a code or a recovery code. */
  @Test
  void browserUnlockNeedsACodeWhenTwoStepSignInIsOn() throws Exception {
    Owner owner = enabledOwner();
    CLOCK.advance(30);
    var start = browserPassword(owner.email());
    var signedIn = send(browserCode(start, "code", code(owner.secret())));
    assertThat(signedIn.getStatus()).isEqualTo(200);
    Signed browser = new Signed(
      BrowserCredentialParser.SESSION_COOKIE + "=" + cookie(signedIn, BrowserCredentialParser.SESSION_COOKIE),
      body(signedIn).path("csrf").asText());
    CLOCK.advance(30);
    java.util.function.Function<com.fasterxml.jackson.databind.node.ObjectNode, MockHttpServletResponse> unlock = content -> {
      try {
        return send(control(post(ApiPaths.BROWSER_UNLOCK)).header("Cookie", browser.cookie())
          .header(BrowserCsrfComponents.HEADER, browser.csrf()).content(content.toString()));
      } catch (Exception failure) {
        throw new IllegalStateException(failure);
      }
    };
    var missing = unlock.apply(JSON.createObjectNode().put("currentPassword", PASSWORD));
    assertThat(missing.getStatus()).isEqualTo(403);
    assertThat(missing.getContentAsString()).isEqualTo("{\"error\":\"browser_code_incorrect\"}");
    var wrong = unlock.apply(JSON.createObjectNode().put("currentPassword", PASSWORD).put("code",
      TotpCodes.at(owner.secret(), CLOCK.instant().plusSeconds(3600))));
    assertThat(wrong.getContentAsString()).isEqualTo("{\"error\":\"browser_code_incorrect\"}");
    assertThat(unlock.apply(JSON.createObjectNode().put("currentPassword", PASSWORD).put("code", code(owner.secret()))
      .put("recoveryCode", owner.recovery().get(0))).getStatus()).as("both proofs").isEqualTo(400);
    var badPassword = unlock.apply(
      JSON.createObjectNode().put("currentPassword", "wrong synthetic password").put("code", code(owner.secret())));
    assertThat(badPassword.getContentAsString()).isEqualTo("{\"error\":\"browser_password_incorrect\"}");
    assertThat(unlock.apply(JSON.createObjectNode().put("currentPassword", PASSWORD).put("code", code(owner.secret())))
      .getStatus()).isEqualTo(204);
    assertThat(unlock.apply(JSON.createObjectNode().put("currentPassword", PASSWORD).put("code", code(owner.secret())))
      .getStatus()).as("the same step again").isEqualTo(403);
    assertThat(unlock
      .apply(JSON.createObjectNode().put("currentPassword", PASSWORD).put("recoveryCode", owner.recovery().get(1)))
      .getStatus()).isEqualTo(204);
    assertThat(unlock
      .apply(JSON.createObjectNode().put("currentPassword", PASSWORD).put("recoveryCode", owner.recovery().get(1)))
      .getStatus()).as("a used recovery code").isEqualTo(403);
  }

  /** Only a finished sign-in names the account: not the password step that still needs a code, and not a refused one. */
  @Test
  void finishedSignInsNameTheirAccountAndOthersDoNot() throws Exception {
    Owner owner = enabledOwner();
    // Turning it on signed in with the password alone first.
    assertThat(ownEvents(owner, "AUTH_LOGIN")).containsExactly("SUCCESS");
    CLOCK.advance(30);
    var start = browserPassword(owner.email());
    assertThat(send(browserCode(start, "code", wrongCode(owner))).getStatus()).isEqualTo(401);
    assertThat(login(owner.email(), "wrong passphrase").getStatus()).isEqualTo(401);
    assertThat(send(browserCode(start, "code", code(owner.secret()))).getStatus()).isEqualTo(200);
    CLOCK.advance(30);
    assertThat(secondStep(challenge(owner), "code", code(owner.secret())).getStatus()).isEqualTo(200);
    assertThat(ownEvents(owner, "AUTH_SECOND_FACTOR", 2)).containsExactly("SUCCESS", "SUCCESS");
    assertThat(ownEvents(owner, "AUTH_LOGIN")).containsExactly("SUCCESS");
    assertThat(ownEvents(owner, "BROWSER_LOGIN", 0)).isEmpty();
    Owner single = owner();
    browserSignIn(single.email());
    assertThat(ownEvents(single, "BROWSER_LOGIN")).containsExactly("SUCCESS");
    String token = bearerLogin(single.email());
    assertThat(ownEvents(single, "AUTH_LOGIN")).containsExactly("SUCCESS");
    var listed = send(get(ApiPaths.ACCOUNT_ACTIVITY).header("Authorization", bearer(token)));
    assertThat(body(listed).path("events").findValuesAsText("action")).contains("BROWSER_LOGIN", "AUTH_LOGIN");
  }

  /** Five wrong codes close the code of every account step for the owner until a sign-in with a code. */
  @Test
  void fiveWrongCodesCloseTheAccountStepsUntilACodeSignIn() throws Exception {
    Owner owner = enabledOwner();
    CLOCK.advance(30);
    var signedIn = send(browserCode(browserPassword(owner.email()), "code", code(owner.secret())));
    assertThat(signedIn.getStatus()).isEqualTo(200);
    Signed browser = new Signed(
      BrowserCredentialParser.SESSION_COOKIE + "=" + cookie(signedIn, BrowserCredentialParser.SESSION_COOKIE),
      body(signedIn).path("csrf").asText());
    CLOCK.advance(30);
    assertThat(unlockWithCode(browser, code(owner.secret()))).isEqualTo("");
    // The code that just worked is right but used: refused, and not counted as a guess.
    for (int i = 0; i < 6; i++)
      assertThat(disableWithCode(owner, code(owner.secret()))).isEqualTo("SECOND_FACTOR_CODE_INVALID");
    // Wrong codes count across routes and sessions, and stay counted though the request changed nothing.
    assertThat(disableWithCode(owner, wrongCode(owner))).isEqualTo("SECOND_FACTOR_CODE_INVALID");
    assertThat(unlockWithCode(browser, wrongCode(owner))).isEqualTo("browser_code_incorrect");
    var codes = send(bearerPost(ApiPaths.ACCOUNT_SECOND_FACTOR_RECOVERY_CODES, owner.token(),
      "{\"password\":\"" + PASSWORD + "\",\"code\":\"" + wrongCode(owner) + "\"}"));
    assertThat(body(codes).path("code").asText()).isEqualTo("SECOND_FACTOR_CODE_INVALID");
    // A wrong password is not a wrong code.
    assertThat(send(bearerPost(ApiPaths.ACCOUNT_SECOND_FACTOR_DISABLE, owner.token(),
      "{\"password\":\"wrong passphrase\",\"code\":\"" + wrongCode(owner) + "\"}")).getStatus()).isEqualTo(403);
    assertThat(disableWithCode(owner, wrongCode(owner))).isEqualTo("SECOND_FACTOR_CODE_INVALID");
    assertThat(disableWithCode(owner, wrongCode(owner))).isEqualTo("SECOND_FACTOR_CODE_INVALID");
    CLOCK.advance(30);
    assertThat(disableWithCode(owner, code(owner.secret()))).as("even the right one")
      .isEqualTo("SECOND_FACTOR_CODES_CLOSED");
    assertThat(unlockWithCode(browser, code(owner.secret()))).isEqualTo("browser_codes_closed");
    // A recovery code still works, there and at sign-in, but opens nothing.
    assertThat(secondStep(challenge(owner), "recoveryCode", owner.recovery().get(0)).getStatus()).isEqualTo(200);
    assertThat(disableWithCode(owner, code(owner.secret()))).isEqualTo("SECOND_FACTOR_CODES_CLOSED");
    assertThat(secondStep(challenge(owner), "code", code(owner.secret())).getStatus()).isEqualTo(200);
    CLOCK.advance(30);
    assertThat(disableWithCode(owner, code(owner.secret()))).isEqualTo("");
  }

  /** Guesses sent at once cannot get past the limit. */
  @Test
  void wrongCodesSentAtOnceAreAllCounted() throws Exception {
    Owner owner = enabledOwner();
    CLOCK.advance(30);
    String wrong = wrongCode(owner);
    List<String> answers = new java.util.ArrayList<>();
    try (var pool = java.util.concurrent.Executors.newFixedThreadPool(4)) {
      List<java.util.concurrent.Future<String>> sent = new java.util.ArrayList<>();
      for (int i = 0; i < 9; i++)
        sent.add(pool.submit(() -> {
          String answer = disableWithCode(owner, wrong);
          // Password checks have a few slots; a request that found none never got to its code.
          for (int retry = 0; retry < 50 && "SECOND_FACTOR_FAILED".equals(answer); retry++) {
            Thread.sleep(50);
            answer = disableWithCode(owner, wrong);
          }
          return answer;
        }));
      for (var answer : sent)
        answers.add(answer.get());
    }
    assertThat(answers).containsOnly("SECOND_FACTOR_CODE_INVALID", "SECOND_FACTOR_CODES_CLOSED");
    assertThat(answers.stream().filter("SECOND_FACTOR_CODE_INVALID"::equals)).hasSize(5);
    assertThat(jdbc.queryForObject("SELECT ai_key_wrong_answers FROM account_second_factor WHERE owner_id = ?",
      Integer.class, owner.id())).isEqualTo(5);
  }

  private static String wrongCode(Owner owner) {
    return TotpCodes.at(owner.secret(), CLOCK.instant().plusSeconds(3600));
  }

  private String disableWithCode(Owner owner, String code) throws Exception {
    var answer = send(bearerPost(ApiPaths.ACCOUNT_SECOND_FACTOR_DISABLE, owner.token(),
      "{\"password\":\"" + PASSWORD + "\",\"code\":\"" + code + "\"}"));
    return answer.getStatus() == 200 ? "" : body(answer).path("code").asText();
  }

  private String unlockWithCode(Signed browser, String code) throws Exception {
    var answer = send(control(post(ApiPaths.BROWSER_UNLOCK)).header("Cookie", browser.cookie())
      .header(BrowserCsrfComponents.HEADER, browser.csrf())
      .content(JSON.createObjectNode().put("currentPassword", PASSWORD).put("code", code).toString()));
    return answer.getStatus() == 204 ? "" : body(answer).path("error").asText();
  }

  private List<String> ownEvents(Owner owner, String action) throws InterruptedException {
    return ownEvents(owner, action, 1);
  }

  /** The outcomes of the owner's own events with this action, once at least {@code expected} have been stored. */
  private List<String> ownEvents(Owner owner, String action, int expected) throws InterruptedException {
    List<String> found = List.of();
    for (int i = 0; i < 50; i++) {
      found = jdbc.queryForList("SELECT outcome FROM security_events WHERE account_id = ? AND action = ?", String.class,
        owner.id(), action);
      if (found.size() >= expected && expected > 0)
        return found;
      if (expected == 0 && i >= 5)
        return found;
      Thread.sleep(100);
    }
    return found;
  }

  record Owner(UUID id, String email, String secret, String token, List<String> recovery) {
  }

  private record Signed(String cookie, String csrf) {
  }

  private Owner owner() {
    UUID id = UUID.randomUUID();
    String email = "second-factor-" + id + "@example.invalid";
    jdbc.update("INSERT INTO users (id,email,password_hash,created_at,legacy_access_granted) VALUES (?,?,?,?,TRUE)", id,
      email, passwords.hash(PasswordHashingService.Work.startup(), PASSWORD), Instant.now().atOffset(ZoneOffset.UTC));
    return new Owner(id, email, null, null, List.of());
  }

  /** An owner with the second factor on, confirmed at the current step, and a bearer session that stayed. */
  private Owner enabledOwner() throws Exception {
    Owner owner = owner();
    String token = bearerLogin(owner.email());
    var setup = send(bearerPost(ApiPaths.ACCOUNT_SECOND_FACTOR_SETUP, token, "{\"password\":\"" + PASSWORD + "\"}"));
    String secret = body(setup).path("secret").asText();
    var confirm = send(bearerPost(ApiPaths.ACCOUNT_SECOND_FACTOR_CONFIRM, token, codeBody(code(secret))));
    assertThat(confirm.getStatus()).isEqualTo(200);
    return new Owner(owner.id(), owner.email(), secret, token, recoveryCodes(body(confirm)));
  }

  private String challenge(Owner owner) throws Exception {
    JsonNode answer = body(login(owner.email(), PASSWORD));
    assertThat(answer.path("secondFactorRequired").asBoolean()).isTrue();
    return answer.path("challenge").asText();
  }

  private static String code(String secret) {
    return TotpCodes.at(secret, CLOCK.instant());
  }

  private static String codeBody(String code) {
    return "{\"code\":\"" + code + "\"}";
  }

  private MockHttpServletResponse secondStep(String challenge, String field, String value) throws Exception {
    return send(post(ApiPaths.AUTH_LOGIN_SECOND_FACTOR).contentType("application/json")
      .content(JSON.createObjectNode().put("challenge", challenge).put(field, value).toString()));
  }

  private MockHttpServletResponse login(String email, String password) throws Exception {
    // A script's bearer sign-in: no Origin or Fetch Metadata, which the API refuses from a page (ADR-0033 §1).
    return send(post(ApiPaths.AUTH_LOGIN).contentType("application/json")
      .content(JSON.createObjectNode().put("email", email).put("password", password).toString()));
  }

  private String bearerLogin(String email) throws Exception {
    var answer = login(email, PASSWORD);
    assertThat(answer.getStatus()).isEqualTo(200);
    return body(answer).path("token").asText();
  }

  private int me(String token) throws Exception {
    return send(post(ApiPaths.AUTH_ME).header("Authorization", bearer(token))).getStatus();
  }

  private int sessions(UUID owner) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM auth_sessions WHERE user_id = ?", Integer.class, owner);
  }

  private int challenges(UUID owner) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM second_factor_challenges WHERE owner_id = ?", Integer.class,
      owner);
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

  private static String bearer(String token) {
    return "Bearer " + token;
  }

  private static MockHttpServletRequestBuilder bearerPost(String path, String token, String content) {
    return post(path).contentType("application/json").header("Authorization", bearer(token)).content(content);
  }

  private static MockHttpServletRequestBuilder browserPost(String path, Signed session, String content) {
    return post(path).contentType("application/json").header("Origin", ORIGIN).header("Cookie", session.cookie())
      .header(BrowserCsrfComponents.HEADER, session.csrf()).content(content);
  }

  private static MockHttpServletRequestBuilder control(MockHttpServletRequestBuilder request) {
    return request.header("Origin", ORIGIN).header("X-Keynest-Browser", "1").contentType("application/json");
  }

  private Signed browserSignIn(String email) throws Exception {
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

  private record BrowserStart(String bootCookie, String csrf, String challenge, MockHttpServletResponse answer) {
  }

  /** Runs the browser password step for an owner with the second factor on. */
  private BrowserStart browserPassword(String email) throws Exception {
    var boot = send(control(post(ApiPaths.BROWSER_BOOTSTRAP)).content("{}"));
    String bootCookie = BrowserCredentialParser.BOOTSTRAP_COOKIE + "="
      + cookie(boot, BrowserCredentialParser.BOOTSTRAP_COOKIE);
    String csrf = body(boot).path("csrf").asText();
    var answer = send(
      control(post(ApiPaths.BROWSER_LOGIN)).header("Cookie", bootCookie).header(BrowserCsrfComponents.HEADER, csrf)
        .content(JSON.createObjectNode().put("email", email).put("password", PASSWORD).toString()));
    assertThat(answer.getStatus()).isEqualTo(200);
    JsonNode json = body(answer);
    assertThat(json.path("secondFactorRequired").asBoolean()).isTrue();
    assertThat(json.path("expiresAt").asText()).isNotBlank();
    return new BrowserStart(bootCookie, csrf, json.path("challenge").asText(), answer);
  }

  private static MockHttpServletRequestBuilder browserCode(BrowserStart start, String field, String value) {
    return control(post(ApiPaths.BROWSER_LOGIN_SECOND_FACTOR)).header("Cookie", start.bootCookie())
      .header(BrowserCsrfComponents.HEADER, start.csrf())
      .content(JSON.createObjectNode().put("challenge", start.challenge()).put(field, value).toString());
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

  private static List<String> recoveryCodes(JsonNode body) {
    List<String> codes = new ArrayList<>();
    body.path("recoveryCodes").forEach(node -> codes.add(node.asText()));
    return codes;
  }

  private static String cookie(MockHttpServletResponse response, String name) {
    for (String header : response.getHeaders("Set-Cookie")) {
      Matcher match = COOKIE.matcher(header);
      if (match.find() && match.group(1).equals(name) && !match.group(2).isEmpty())
        return match.group(2);
    }
    return null;
  }

  static final class MutableClock extends Clock {
    private volatile Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);

    void advance(long seconds) {
      now = now.plusSeconds(seconds);
    }

    /** Moves to 15 seconds into the current 30-second step. */
    void toMidStep() {
      long seconds = now.getEpochSecond();
      now = Instant.ofEpochSecond(seconds - Math.floorMod(seconds, 30) + 15);
    }

    @Override
    public Instant instant() {
      return now;
    }

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }
  }
}
