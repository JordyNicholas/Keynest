package dev.keynest.manager.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.keynest.manager.ai.AiAdmission;
import dev.keynest.manager.ai.AiFailure;
import dev.keynest.manager.ai.AiProvider;
import dev.keynest.manager.ai.PolicyFacts;
import dev.keynest.manager.ai.ProviderCredential;
import dev.keynest.manager.ai.SavedAiKeyTestAccess;
import dev.keynest.manager.ai.SavedAiKeys;
import dev.keynest.manager.ai.UnlimitedAiAdmission;
import dev.keynest.manager.auth.secondfactor.TestAuthenticator;
import dev.keynest.manager.auth.secondfactor.TotpCodes;
import dev.keynest.manager.http.ApiPaths;
import dev.keynest.manager.policy.StatedRules;
import dev.keynest.manager.security.PasswordHashingService;
import dev.keynest.manager.vault.export.EncryptedVaultBackup;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.bean.override.convention.TestBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * ADR-0041 build step 1 over HTTP, on H2 and PostgreSQL: saving a provider key only with a fresh password and code,
 * confirming a browser session once, using the key, and everything that refuses it or ends it. The provider is a fake
 * that counts its calls, so a case that must not reach a provider can say so.
 */
@SpringBootTest(properties = {"keynest.rate-limit.enabled=false", "keynest.second-factor.setup-enabled=true",
  "keynest.login-throttle.failure-limit=50", "keynest.browser-session.enabled=true",
  "keynest.browser-session.origin=https://keynest.example", "keynest.browser-session.lifetime=7d",
  "keynest.browser-session.idle-timeout=8h", "keynest.ai.enabled=true", "keynest.ai.saved-keys-enabled=true",
  "keynest.ai.rules-error-enabled=true", "keynest.ai.rules-suggest-enabled=true"})
@AutoConfigureMockMvc
@Import(SavedAiKeyHttpContract.Config.class)
abstract class SavedAiKeyHttpContract {
  private static final String ORIGIN = "https://keynest.example";
  static final String PASSWORD = "Synthetic saved key passphrase!42";
  private static final String POLICY = dev.keynest.policy.PasswordPolicy.DEFAULT_POLICY_ID;
  private static final String ITEM = "aB2#cD3$eF4%gH5&jK6*";
  static final String KEY = "synthetic-provider-key-ABCDEF0123456789";
  static final String OTHER_KEY = "synthetic-other-key-9876543210ZYXWVU";
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final Pattern COOKIE = Pattern.compile("^(__Host-keynest-(?:session|bootstrap))=([A-Za-z0-9_-]*)");
  static final SecondFactorHttpContract.MutableClock CLOCK = new SecondFactorHttpContract.MutableClock();

  /** Stands for a provider: it answers what the case sets, and counts what reached it. */
  static final class FakeProvider implements AiProvider {
    private final String id;
    final AtomicInteger calls = new AtomicInteger();
    final AtomicInteger checks = new AtomicInteger();
    volatile KeyCheck check = KeyCheck.ACCEPTED;
    volatile AiFailure.Code failure;
    volatile Runnable during = () -> {
    };
    volatile String lastKey;

    FakeProvider(String id) {
      this.id = id;
    }

    void reset() {
      calls.set(0);
      checks.set(0);
      check = KeyCheck.ACCEPTED;
      failure = null;
      during = () -> {
      };
      lastKey = null;
    }

    private void seen(ProviderCredential credential) {
      lastKey = credential.appearsIn(KEY) ? KEY : credential.appearsIn(OTHER_KEY) ? OTHER_KEY : "?";
    }

    @Override
    public String id() {
      return id;
    }

    @Override
    public String name() {
      return "Provider " + id;
    }

    @Override
    public boolean configured() {
      return true;
    }

    @Override
    public String explain(PolicyFacts facts, ProviderCredential credential) {
      calls.incrementAndGet();
      seen(credential);
      during.run();
      if (failure != null)
        throw new AiFailure(failure);
      return "A short explanation.";
    }

    @Override
    public StatedRules suggestRules(String ruleText, ProviderCredential credential) {
      calls.incrementAndGet();
      seen(credential);
      return null;
    }

    @Override
    public StatedRules readRulesError(String error, ProviderCredential credential) {
      return suggestRules(error, credential);
    }

    @Override
    public dev.keynest.manager.ai.BreachFields readBreachNotice(String cleaned, ProviderCredential credential) {
      calls.incrementAndGet();
      seen(credential);
      return null;
    }

    @Override
    public KeyCheck check(ProviderCredential credential) {
      checks.incrementAndGet();
      seen(credential);
      during.run();
      return check;
    }
  }

  @TestConfiguration
  static class Config {
    @Bean
    FakeProvider first() {
      return new FakeProvider("fake-one");
    }

    @Bean
    FakeProvider second() {
      return new FakeProvider("fake-two");
    }

    @Bean
    @Primary
    AiAdmission unlimited() {
      return UnlimitedAiAdmission.create();
    }
  }

  @TestBean(name = "vaultQueryClock", methodName = "testClock")
  Clock clock;
  @Autowired
  MockMvc http;
  @Autowired
  JdbcTemplate jdbc;
  @Autowired
  PasswordHashingService passwords;
  @Autowired
  dev.keynest.manager.auth.LoginAttemptLimiter attempts;
  @Autowired
  SavedAiKeys savedKeys;
  @Autowired
  FakeProvider first;
  @Autowired
  FakeProvider second;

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
    client = "10.79." + java.util.concurrent.ThreadLocalRandom.current().nextInt(256) + "."
      + java.util.concurrent.ThreadLocalRandom.current().nextInt(1, 255);
    CLOCK.advance(120);
    CLOCK.toMidStep();
    first.reset();
    second.reset();
  }

  // ---- saving, listing, using, removing ------------------------------------------------------------------------------

  @Test
  void aKeyIsSavedOnceProvenUsedWithoutAskingAgainAndRemoved() throws Exception {
    Owner owner = enabledOwner();
    Signed browser = browserSignIn(owner);
    JsonNode empty = list(browser);
    assertThat(empty.path("available").asBoolean()).isTrue();
    assertThat(empty.path("secondFactor").asBoolean()).isTrue();
    assertThat(empty.path("keys")).isEmpty();
    assertThat(empty.path("confirmation").isNull()).isTrue();
    assertThat(empty.path("providers").findValuesAsText("id")).containsExactly("fake-one", "fake-two");

    Signed confirmed = confirm(browser, owner, true);
    var saved = save(confirmed, "fake-one", KEY);
    assertThat(saved.getStatus()).isEqualTo(200);
    assertThat(saved.getHeader("Cache-Control")).contains("no-store");
    assertThat(body(saved).path("checked").asBoolean()).isTrue();
    assertThat(saved.getContentAsString()).doesNotContain(KEY, KEY.substring(KEY.length() - 4));
    assertThat(first.checks).hasValue(1);
    assertThat(second.checks).hasValue(0);
    // Nothing stored holds the key in the clear.
    byte[] sealed = sealed(owner, "fake-one");
    assertThat(new String(sealed, StandardCharsets.ISO_8859_1)).doesNotContain(KEY);

    // The password confirmation also covers the first use.
    var explained = explain(confirmed, "fake-one");
    assertThat(explained.getStatus()).isEqualTo(200);
    assertThat(first.lastKey).isEqualTo(KEY);
    assertThat(second.calls).hasValue(0);
    JsonNode listed = list(confirmed);
    assertThat(listed.toString()).doesNotContain(KEY);
    assertThat(listed.path("keys")).hasSize(1);
    assertThat(listed.path("keys").get(0).path("providerName").asText()).isEqualTo("Provider fake-one");
    assertThat(listed.path("keys").get(0).path("lastUsedAt").isNull()).isFalse();
    assertThat(listed.path("confirmation").path("usesLeft").asInt()).isEqualTo(49);
    assertThat(events(owner, "AI_KEY_SAVE", "SUCCESS")).isPositive();
    assertThat(events(owner, "AI_KEY_CONFIRM", "SUCCESS")).isPositive();
    assertThat(events(owner, "AI_KEY_USE", "SUCCESS")).isPositive();
    // Every event of this owner is stored now. A use is counted for the owner but never listed in Recent activity.
    assertThat(send(browserGet(ApiPaths.ACCOUNT_ACTIVITY, confirmed)).getContentAsString()).contains("AI_KEY_SAVE")
      .doesNotContain("AI_KEY_USE");

    // Replacing keeps one row, with a new key ID.
    UUID before = keyId(owner, "fake-one");
    assertThat(save(confirmed, "fake-one", OTHER_KEY).getStatus()).isEqualTo(200);
    assertThat(keyId(owner, "fake-one")).isNotEqualTo(before);
    assertThat(explain(confirmed, "fake-one").getStatus()).isEqualTo(200);
    assertThat(first.lastKey).isEqualTo(OTHER_KEY);

    var removed = send(browserPost(remove("fake-one"), confirmed, json()));
    assertThat(removed.getStatus()).isEqualTo(200);
    assertThat(body(removed).path("removed").asBoolean()).isTrue();
    var again = send(browserPost(remove("fake-one"), confirmed, json()));
    assertThat(again.getStatus()).isEqualTo(404);
    assertThat(error(again)).isEqualTo("AI_SAVED_KEY_MISSING");
    assertThat(error(explain(confirmed, "fake-one"))).isEqualTo("AI_SAVED_KEY_MISSING");
    assertThat(events(owner, "AI_KEY_REMOVE", "SUCCESS")).isPositive();
  }

  @Test
  void theProvidersAnswerDecidesWhetherAKeyIsSaved() throws Exception {
    Owner owner = enabledOwner();
    Signed browser = confirm(browserSignIn(owner), owner, true);
    first.check = AiProvider.KeyCheck.REFUSED;
    var refused = save(browser, "fake-one", KEY);
    assertThat(refused.getStatus()).isEqualTo(400);
    assertThat(error(refused)).isEqualTo("AI_KEY_NOT_ACCEPTED");
    assertThat(rows(owner)).isZero();
    // A mistyped key is corrected without a new code; an answer that settles nothing saves the key and says so.
    first.check = AiProvider.KeyCheck.UNKNOWN;
    var unsure = save(browser, "fake-one", KEY);
    assertThat(unsure.getStatus()).isEqualTo(200);
    assertThat(body(unsure).path("checked").asBoolean()).isFalse();
    assertThat(rows(owner)).isEqualTo(1);
    // An earlier key stays when its replacement is refused.
    first.check = AiProvider.KeyCheck.REFUSED;
    assertThat(save(browser, "fake-one", OTHER_KEY).getStatus()).isEqualTo(400);
    assertThat(explain(browser, "fake-one").getStatus()).isEqualTo(200);
    assertThat(first.lastKey).isEqualTo(KEY);
  }

  @Test
  void savingNeedsTheFreshPasswordAndCodeAndNeverReachesTheProviderWithoutThem() throws Exception {
    Owner owner = enabledOwner();
    Signed browser = browserSignIn(owner);
    assertThat(error(save(browser, "fake-one", KEY))).isEqualTo("AI_KEY_PROOF_REQUIRED");
    // Two-step sign-in off.
    Owner plain = owner();
    assertThat(error(save(browserSignInPasswordOnly(plain.email()), "fake-one", KEY)))
      .isEqualTo("AI_KEY_SECOND_FACTOR_OFF");
    // A bearer session, no CSRF value, no or two keys, an unknown provider, a bad body.
    var bearer = send(post(ApiPaths.ACCOUNT_AI_KEYS).contentType("application/json").header("X-Keynest-AI-Key", KEY)
      .header("Authorization", "Bearer " + owner.token()).content(json().put("providerId", "fake-one").toString()));
    assertThat(bearer.getStatus()).isEqualTo(403);
    assertThat(error(bearer)).isEqualTo("AI_KEY_SESSION_REQUIRED");
    Signed confirmed = confirm(browser, owner, true);
    assertThat(send(post(ApiPaths.ACCOUNT_AI_KEYS).contentType("application/json").header("Origin", ORIGIN)
      .header("Cookie", confirmed.cookie()).header("X-Keynest-AI-Key", KEY)
      .content(json().put("providerId", "fake-one").toString())).getStatus()).isEqualTo(403);
    assertThat(error(send(browserPost(ApiPaths.ACCOUNT_AI_KEYS, confirmed, json().put("providerId", "fake-one")))))
      .isEqualTo("AI_CREDENTIAL_REQUIRED");
    assertThat(error(send(browserPost(ApiPaths.ACCOUNT_AI_KEYS, confirmed, json().put("providerId", "fake-one"))
      .header("X-Keynest-AI-Key", KEY, OTHER_KEY)))).isEqualTo("AI_CREDENTIAL_INVALID");
    assertThat(error(save(confirmed, "nobody", KEY))).isEqualTo("AI_PROVIDER_UNSUPPORTED");
    assertThat(
      error(send(browserPost(ApiPaths.ACCOUNT_AI_KEYS, confirmed, json().put("providerId", "fake-one").put("key", KEY))
        .header("X-Keynest-AI-Key", KEY))))
      .isEqualTo("AI_KEY_INVALID_REQUEST");
    // The five minutes are over.
    CLOCK.advance(5 * 60 + 1);
    assertThat(error(save(confirmed, "fake-one", KEY))).isEqualTo("AI_KEY_PROOF_REQUIRED");
    assertThat(first.checks).hasValue(0);
    assertThat(rows(owner)).isZero();
  }

  @Test
  void aProofThatEndsDuringTheCheckSavesNothing() throws Exception {
    Owner owner = enabledOwner();
    Signed browser = confirm(browserSignIn(owner), owner, true);
    first.during = () -> CLOCK.advance(5 * 60 + 1);
    assertThat(error(save(browser, "fake-one", KEY))).isEqualTo("AI_KEY_PROOF_REQUIRED");
    // Signed out, two-step off and the password changed while the provider answers.
    first.reset();
    Signed second = confirm(browserSignIn(owner), owner, true);
    first.during = () -> jdbc.update("DELETE FROM auth_sessions WHERE user_id = ?", owner.id());
    assertThat(error(save(second, "fake-one", KEY))).isEqualTo("AI_KEY_SESSION_ENDED");
    first.reset();
    Signed third = confirm(browserSignIn(owner), owner, true);
    first.during = () -> jdbc.update("DELETE FROM account_second_factor WHERE owner_id = ?", owner.id());
    assertThat(error(save(third, "fake-one", KEY))).isEqualTo("AI_KEY_SECOND_FACTOR_OFF");
    assertThat(rows(owner)).isZero();
    Owner changed = enabledOwner();
    first.reset();
    Signed fourth = confirm(browserSignIn(changed), changed, true);
    first.during = () -> jdbc.update("UPDATE users SET password_hash = 'changed' WHERE id = ?", changed.id());
    assertThat(error(save(fourth, "fake-one", KEY))).isEqualTo("AI_KEY_SESSION_ENDED");
    assertThat(rows(changed)).isZero();
  }

  // ---- the confirmation ----------------------------------------------------------------------------------------------

  @Test
  void aConfirmationReplacesTheSessionKeepsItsStartAndItsRevealCount() throws Exception {
    Owner owner = enabledOwner();
    Signed browser = browserSignIn(owner);
    String oldDigest = digest(owner);
    for (int i = 0; i < 10; i++)
      jdbc.update("INSERT INTO browser_session_reveals (session_digest, revealed_at) VALUES (?, ?)", oldDigest,
        CLOCK.instant().atOffset(ZoneOffset.UTC));
    OffsetDateTime started = jdbc.queryForObject("SELECT created_at FROM auth_sessions WHERE token_digest = ?",
      OffsetDateTime.class, oldDigest);
    CLOCK.advance(60);
    // The password alone, or a recovery code, confirms nothing; the session stays as it was.
    assertThat(confirm(browser, json().put("password", PASSWORD)).getStatus()).isEqualTo(400);
    assertThat(
      confirm(browser, json().put("password", PASSWORD).put("recoveryCode", owner.recovery().get(0))).getStatus())
      .isEqualTo(400);
    var answer = confirm(browser, json().put("password", PASSWORD).put("code", nextCode(owner)));
    assertThat(answer.getStatus()).isEqualTo(200);
    assertThat(answer.getHeader("Cache-Control")).contains("no-store");
    Signed next = signed(answer);
    assertThat(next.cookie()).isNotEqualTo(browser.cookie());
    // The old cookie, a stolen copy included, is over; the new session has the same start and the same count.
    assertThat(send(browserGet(ApiPaths.ACCOUNT_AI_KEYS, browser)).getStatus()).isEqualTo(401);
    assertThat(list(next).path("confirmation").path("saveUntil").isNull()).isFalse();
    String newDigest = digest(owner);
    assertThat(newDigest).isNotEqualTo(oldDigest);
    assertThat(jdbc
      .queryForObject("SELECT created_at FROM auth_sessions WHERE token_digest = ?", OffsetDateTime.class, newDigest)
      .toInstant()).isEqualTo(started.toInstant());
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM browser_session_reveals WHERE session_digest = ?",
      Integer.class, newDigest)).isEqualTo(10);
    var item = send(browserPost(ApiPaths.VAULT_ITEMS, next, json().put("label", "Item").put("password", ITEM)));
    assertThat(item.getStatus()).isEqualTo(200);
    var eleventh = send(
      browserPost(ApiPaths.VAULT_ITEMS + "/" + body(item).path("id").asText() + "/reveal", next, json()));
    assertThat(eleventh.getStatus()).isEqualTo(403);
    assertThat(error(eleventh)).isEqualTo("reveal_unlock_required");
    // The owner's other sessions are not touched and not confirmed.
    Signed other = browserSignIn(owner);
    assertThat(list(other).path("confirmation").isNull()).isTrue();
    assertThat(list(next).path("confirmation").isNull()).isFalse();
  }

  @Test
  void usingAKeyNeedsThisSessionsOwnConfirmation() throws Exception {
    Owner owner = enabledOwner();
    Signed saver = savedKey(owner);
    Signed browser = browserSignIn(owner);
    assertThat(error(explain(browser, "fake-one"))).isEqualTo("AI_KEY_CONFIRMATION_REQUIRED");
    assertThat(explain(browser, "fake-one").getStatus()).isEqualTo(403);
    assertThat(first.calls).hasValue(0);
    // A code without the password confirms use, not saving.
    Signed confirmed = confirm(browser, owner, false);
    assertThat(list(confirmed).path("confirmation").path("saveUntil").isNull()).isTrue();
    assertThat(error(save(confirmed, "fake-two", KEY))).isEqualTo("AI_KEY_PROOF_REQUIRED");
    assertThat(explain(confirmed, "fake-one").getStatus()).isEqualTo(200);
    assertThat(suggest(confirmed, "fake-one").getStatus()).isEqualTo(200);
    assertThat(first.calls).hasValue(2);
    // A later confirmation without the password keeps what is left of the five minutes, and no more.
    Signed again = confirm(saver, owner, false);
    assertThat(list(again).path("confirmation").path("saveUntil").isNull()).isFalse();
    // Nothing saved: nothing to confirm, and nothing is checked or counted.
    Owner none = enabledOwner();
    Signed empty = browserSignIn(none);
    var missing = confirm(empty, json().put("code", "000000"));
    assertThat(missing.getStatus()).isEqualTo(409);
    assertThat(error(missing)).isEqualTo("AI_SAVED_KEY_MISSING");
    assertThat(wrongAnswers(none)).isZero();
    // Another owner's key is never reached.
    assertThat(error(explain(confirm(empty, none, true), "fake-one"))).isEqualTo("AI_SAVED_KEY_MISSING");
  }

  @Test
  void aConfirmationEndsAfterTwelveHoursOrFiftyUses() throws Exception {
    Owner owner = enabledOwner();
    Signed browser = savedKey(owner);
    jdbc.update("UPDATE browser_session_ai_confirmations SET uses_left = 1 WHERE owner_id = ?", owner.id());
    // Two uses at once with one left: one reaches the provider.
    var statuses = together(() -> explain(browser, "fake-one").getStatus(),
      () -> explain(browser, "fake-one").getStatus());
    assertThat(statuses).containsExactlyInAnyOrder(200, 403);
    assertThat(first.calls).hasValue(1);
    assertThat(error(explain(browser, "fake-one"))).isEqualTo("AI_KEY_CONFIRMATION_REQUIRED");
    Signed again = confirm(browser, owner, false);
    assertThat(list(again).path("confirmation").path("usesLeft").asInt()).isEqualTo(50);
    // Twelve hours, also in a seven-day session.
    CLOCK.advance(Duration.ofHours(6).toSeconds());
    assertThat(explain(again, "fake-one").getStatus()).isEqualTo(200);
    CLOCK.advance(Duration.ofHours(6).toSeconds() + 1);
    assertThat(list(again).path("confirmation").isNull()).isTrue();
    assertThat(error(explain(again, "fake-one"))).isEqualTo("AI_KEY_CONFIRMATION_REQUIRED");
    assertThat(first.calls).hasValue(2);
  }

  /** ADR-0033 §2: wrong passwords on another step pause this one and the two-step and passkey steps too. */
  @Test
  void tooManyWrongPasswordsElsewherePauseTheConfirmationWithoutCountingAgainstIt() throws Exception {
    Owner owner = enabledOwner();
    Signed browser = browserSignIn(owner);
    // These tests raise the limit to 50.
    String digest = jdbc.queryForObject(
      "SELECT token_digest FROM auth_sessions WHERE user_id = ? AND transport_kind = 'BROWSER_COOKIE'", String.class,
      owner.id());
    for (int i = 0; i < 50; i++)
      try (var attempt = attempts.beginSessionPassword(digest)) {
        attempt.failed();
      }
    ObjectNode right = json().put("password", PASSWORD).put("code", nextCode(owner));
    for (String path : List.of(ApiPaths.ACCOUNT_AI_KEYS_CONFIRM, ApiPaths.ACCOUNT_PASSKEYS_OPTIONS,
      ApiPaths.ACCOUNT_SECOND_FACTOR_RECOVERY_CODES)) {
      var paused = send(browserPost(path, browser, right));
      assertThat(paused.getStatus()).as(path).isEqualTo(429);
      assertThat(paused.getContentAsString()).as(path).contains("RATE_LIMITED");
      assertThat(Integer.parseInt(paused.getHeader("Retry-After"))).as(path).isBetween(1, 30);
    }
    assertThat(wrongAnswers(owner)).isZero();
  }

  @Test
  void fiveWrongAnswersCloseItUntilARightCodeAtSignIn() throws Exception {
    Owner owner = enabledOwner();
    Signed browser = savedKey(owner);
    Signed other = browserSignIn(owner);
    // The password, the code and both uses count together, in every session.
    assertThat(error(confirm(browser, json().put("password", "Not the passphrase!42").put("code", nextCode(owner)))))
      .isEqualTo("AI_KEY_PASSWORD_INCORRECT");
    assertThat(error(confirm(browser, json().put("code", wrongCode(owner))))).isEqualTo("AI_KEY_CODE_INCORRECT");
    assertThat(error(confirm(other, json().put("password", PASSWORD).put("code", wrongCode(owner)))))
      .isEqualTo("AI_KEY_CODE_INCORRECT");
    assertThat(wrongAnswers(owner)).isEqualTo(3);
    // A password change and its new session keep the count.
    assertThat(changePassword(browser, PASSWORD, "Another synthetic passphrase!43").getStatus()).isEqualTo(200);
    assertThat(wrongAnswers(owner)).isEqualTo(3);
    jdbc.update("UPDATE users SET password_hash = ? WHERE id = ?",
      passwords.hash(PasswordHashingService.Work.startup(), PASSWORD), owner.id());
    Signed fresh = browserSignInWithRecoveryCode(owner, 0);
    assertThat(wrongAnswers(owner)).isEqualTo(3);
    assertThat(error(confirm(fresh, json().put("code", wrongCode(owner))))).isEqualTo("AI_KEY_CODE_INCORRECT");
    assertThat(error(confirm(fresh, json().put("code", wrongCode(owner))))).isEqualTo("AI_KEY_CODE_INCORRECT");
    // Closed: a right code is not even checked, for using and for saving.
    assertThat(error(confirm(fresh, json().put("code", nextCode(owner))))).isEqualTo("AI_KEY_CONFIRMATION_CLOSED");
    assertThat(error(confirm(fresh, json().put("password", PASSWORD).put("code", nextCode(owner)))))
      .isEqualTo("AI_KEY_CONFIRMATION_CLOSED");
    assertThat(wrongAnswers(owner)).isEqualTo(5);
    // Using a key once keeps working.
    var once = send(
      browserPost(ApiPaths.AI_EXPLAIN, fresh, json().put("providerId", "fake-one").put("policyId", POLICY))
        .header("X-Keynest-AI-Key", OTHER_KEY));
    assertThat(once.getStatus()).isEqualTo(200);
    // Signing in with a code opens it again.
    Signed back = browserSignIn(owner);
    assertThat(wrongAnswers(owner)).isZero();
    assertThat(explain(confirm(back, owner, false), "fake-one").getStatus()).isEqualTo(200);
  }

  @Test
  void wrongAnswersSentTogetherStillStopAtFive() throws Exception {
    Owner owner = enabledOwner();
    Signed browser = savedKey(owner);
    List<Callable<String>> answers = new ArrayList<>();
    String wrong = wrongCode(owner);
    for (int i = 0; i < 9; i++)
      answers.add(() -> error(confirm(browser, json().put("code", wrong))));
    @SuppressWarnings("unchecked")
    Callable<String>[] all = answers.toArray(new Callable[0]);
    var given = together(all);
    assertThat(given).filteredOn("AI_KEY_CODE_INCORRECT"::equals).hasSize(5);
    assertThat(given).filteredOn("AI_KEY_CONFIRMATION_CLOSED"::equals).hasSize(4);
    assertThat(wrongAnswers(owner)).isEqualTo(5);
  }

  @Test
  void aCodeThatWasAlreadyUsedSaysSoAndIsNotCounted() throws Exception {
    Owner owner = enabledOwner();
    Signed saver = savedKey(owner);
    BrowserStart start = browserPassword(owner.email());
    String code = nextCode(owner);
    Signed browser = signed(send(browserFinish(start, "code", code)));
    var again = confirm(browser, json().put("code", code));
    assertThat(again.getStatus()).isEqualTo(403);
    assertThat(error(again)).isEqualTo("AI_KEY_CODE_ALREADY_USED");
    assertThat(wrongAnswers(owner)).isZero();
    // A right answer clears earlier wrong ones, and works in the same session.
    assertThat(error(confirm(browser, json().put("code", wrongCode(owner))))).isEqualTo("AI_KEY_CODE_INCORRECT");
    assertThat(wrongAnswers(owner)).isEqualTo(1);
    confirm(browser, owner, false);
    assertThat(wrongAnswers(owner)).isZero();
    assertThat(list(saver).path("keys")).hasSize(1);
  }

  @Test
  void aPasskeyConfirmsOnlyWithAChallengeForThisStepAndPasskeyRequiredStopsCodes() throws Exception {
    Owner owner = enabledOwner();
    Signed browser = savedKey(owner);
    var authenticator = addPasskey(owner, browser);
    // Adding a passkey ended every confirmation of the owner.
    assertThat(list(browser).path("confirmation").isNull()).isTrue();
    // Made for unlocking, or for saving: wrong here, and spent.
    assertThat(error(confirm(browser, json().put("passkey", authenticator.sign(check(browser, "unlock"))))))
      .isEqualTo("AI_KEY_PASSKEY_INCORRECT");
    assertThat(error(confirm(browser, json().put("passkey", authenticator.sign(check(browser, "ai-key-save"))))))
      .isEqualTo("AI_KEY_PASSKEY_INCORRECT");
    assertThat(wrongAnswers(owner)).isEqualTo(2);
    JsonNode leftOpen = check(browser, "unlock");
    var confirmed = confirm(browser, json().put("passkey", authenticator.sign(check(browser, "ai-key-use"))));
    assertThat(confirmed.getStatus()).isEqualTo(200);
    assertThat(wrongAnswers(owner)).isZero();
    assertThat(events(owner, "AI_KEY_CONFIRM_PASSKEY", "SUCCESS")).isPositive();
    assertThat(leftOpen.isMissingNode()).isFalse();
    assertThat(
      jdbc.queryForObject("SELECT COUNT(*) FROM passkey_ceremonies WHERE owner_id = ?", Integer.class, owner.id()))
      .isZero();
    Signed next = signed(confirmed);
    assertThat(explain(next, "fake-one").getStatus()).isEqualTo(200);
    // With Passkey required on, a code is refused without being checked or counted, and a passkey also saves.
    var on = send(browserPost(ApiPaths.ACCOUNT_PASSKEYS_REQUIRED, next, json().put("required", true)
      .put("password", PASSWORD).put("passkey", authenticator.sign(check(next, "required")))));
    assertThat(on.getStatus()).isEqualTo(200);
    assertThat(list(next).path("confirmation").isNull()).isTrue();
    assertThat(error(confirm(next, json().put("code", nextCode(owner))))).isEqualTo("AI_KEY_PASSKEY_REQUIRED");
    assertThat(wrongAnswers(owner)).isZero();
    var toSave = confirm(next,
      json().put("password", PASSWORD).put("passkey", authenticator.sign(check(next, "ai-key-save"))));
    assertThat(toSave.getStatus()).isEqualTo(200);
    assertThat(save(signed(toSave), "fake-two", OTHER_KEY).getStatus()).isEqualTo(200);
  }

  @Test
  void everythingThatEndsAConfirmationEndsItInEverySession() throws Exception {
    Owner owner = enabledOwner();
    savedKey(owner);
    // New recovery codes.
    Signed one = confirm(browserSignIn(owner), owner, false);
    Signed two = confirm(browserSignIn(owner), owner, false);
    assertThat(confirmations(owner)).isEqualTo(3);
    var codes = send(browserPost(ApiPaths.ACCOUNT_SECOND_FACTOR_RECOVERY_CODES, one,
      json().put("password", PASSWORD).put("code", nextCode(owner))));
    assertThat(codes.getStatus()).isEqualTo(200);
    assertThat(confirmations(owner)).isZero();
    assertThat(error(explain(two, "fake-one"))).isEqualTo("AI_KEY_CONFIRMATION_REQUIRED");
    // Signing out one session.
    one = confirm(one, owner, false);
    two = confirm(two, owner, false);
    assertThat(send(control(post(ApiPaths.BROWSER_LOGOUT)).header("Cookie", one.cookie())
      .header(BrowserCsrfComponents.HEADER, one.csrf()).content("{}")).getStatus()).isEqualTo(204);
    assertThat(confirmations(owner)).isZero();
    // Removing a passkey.
    var authenticator = addPasskey(owner, two);
    assertThat(authenticator).isNotNull();
    two = confirm(two, owner, false);
    String id = body(send(browserGet(ApiPaths.ACCOUNT_PASSKEYS, two))).path("passkeys").get(0).path("id").asText();
    assertThat(
      send(browserPost(ApiPaths.ACCOUNT_PASSKEYS + "/" + id + "/remove", two, json().put("password", PASSWORD)))
        .getStatus())
      .isEqualTo(200);
    assertThat(confirmations(owner)).isZero();
    // A password change.
    two = confirm(two, owner, false);
    assertThat(changePassword(two, PASSWORD, "Another synthetic passphrase!43").getStatus()).isEqualTo(200);
    assertThat(confirmations(owner)).isZero();
    assertThat(rows(owner)).isEqualTo(1);
    assertThat(first.calls).hasValue(0);
  }

  /** Each owner request extends the session; its CSRF value must last as long, or an active session stops working. */
  @Test
  void anActiveSessionsCsrfValueLastsAsLongAsTheSession() throws Exception {
    Signed browser = browserSignIn(enabledOwner());
    for (int i = 0; i < 6; i++) {
      CLOCK.advance(Duration.ofHours(6).toSeconds());
      assertThat(send(browserGet(ApiPaths.ACCOUNT_AI_KEYS, browser)).getStatus()).as("after %d hours", 6 * (i + 1))
        .isEqualTo(200);
    }
    CLOCK.advance(Duration.ofHours(8).toSeconds() + 1);
    assertThat(send(browserGet(ApiPaths.ACCOUNT_AI_KEYS, browser)).getStatus()).isEqualTo(401);
  }

  // ---- what refuses a saved key --------------------------------------------------------------------------------------

  @Test
  void aRequestNamesExactlyOneKeySource() throws Exception {
    Owner owner = enabledOwner();
    Signed browser = savedKey(owner);
    ObjectNode both = json().put("providerId", "fake-one").put("policyId", POLICY).put("savedKey", true);
    assertThat(error(send(browserPost(ApiPaths.AI_EXPLAIN, browser, both).header("X-Keynest-AI-Key", KEY))))
      .isEqualTo("AI_INVALID_REQUEST");
    ObjectNode neither = json().put("providerId", "fake-one").put("policyId", POLICY);
    assertThat(error(send(browserPost(ApiPaths.AI_EXPLAIN, browser, neither)))).isEqualTo("AI_CREDENTIAL_REQUIRED");
    assertThat(error(send(browserPost(ApiPaths.AI_EXPLAIN, browser, neither.deepCopy().put("savedKey", false)))))
      .isEqualTo("AI_CREDENTIAL_REQUIRED");
    assertThat(error(send(browserPost(ApiPaths.AI_EXPLAIN, browser, neither.deepCopy().put("savedKey", "true")))))
      .isEqualTo("AI_INVALID_REQUEST");
    assertThat(error(send(browserPost(ApiPaths.AI_EXPLAIN, browser, both.deepCopy().put("extra", 1)))))
      .isEqualTo("AI_INVALID_REQUEST");
    // Bearer sessions, used by scripts, can list and remove but not use a saved key.
    var bearer = send(post(ApiPaths.AI_EXPLAIN).contentType("application/json")
      .header("Authorization", "Bearer " + owner.token()).content(both.toString()));
    assertThat(bearer.getStatus()).isEqualTo(403);
    assertThat(error(bearer)).isEqualTo("AI_KEY_SESSION_REQUIRED");
    // ADR-0046 §4: reading a website's error takes its key the same way.
    ObjectNode error = json().put("providerId", "fake-one").put("text", "At most 18 characters.").put("savedKey", true);
    assertThat(error(send(browserPost(ApiPaths.AI_RULES_READ_ERROR, browser, error).header("X-Keynest-AI-Key", KEY))))
      .isEqualTo("AI_INVALID_REQUEST");
    assertThat(error(send(post(ApiPaths.AI_RULES_READ_ERROR).contentType("application/json")
      .header("Authorization", "Bearer " + owner.token()).content(error.toString()))))
      .isEqualTo("AI_KEY_SESSION_REQUIRED");
    assertThat(first.calls).hasValue(0);
    assertThat(send(browserPost(ApiPaths.AI_RULES_READ_ERROR, browser, error)).getStatus()).isEqualTo(200);
    assertThat(first.calls).hasValue(1);
    first.calls.set(0);
    // No CSRF value.
    assertThat(send(post(ApiPaths.AI_EXPLAIN).contentType("application/json").header("Origin", ORIGIN)
      .header("Cookie", browser.cookie()).content(both.toString())).getStatus()).isEqualTo(403);
    assertThat(first.calls).hasValue(0);
    var listed = send(get(ApiPaths.ACCOUNT_AI_KEYS).header("Authorization", "Bearer " + owner.token()));
    assertThat(body(listed).path("available").asBoolean()).isFalse();
    assertThat(body(listed).path("keys")).hasSize(1);
    var removed = send(post(remove("fake-one")).contentType("application/json")
      .header("Authorization", "Bearer " + owner.token()).content("{}"));
    assertThat(body(removed).path("removed").asBoolean()).isTrue();
  }

  @Test
  void aMovedOrOldEnvelopeNeverReachesAProvider() throws Exception {
    Owner owner = enabledOwner();
    Signed browser = savedKey(owner);
    assertThat(save(browser, "fake-two", OTHER_KEY).getStatus()).isEqualTo(200);
    byte[] one = sealed(owner, "fake-one");
    byte[] two = sealed(owner, "fake-two");
    // To another provider: a key saved for one is never sent to the other.
    jdbc.update("UPDATE account_ai_keys SET sealed_key = ? WHERE owner_id = ? AND provider_id = 'fake-two'", one,
      owner.id());
    assertThat(error(explain(browser, "fake-two"))).isEqualTo("AI_SAVED_KEY_UNAVAILABLE");
    // With its key ID too, still the wrong provider.
    jdbc.update("UPDATE account_ai_keys SET key_id = ? WHERE owner_id = ? AND provider_id = 'fake-two'",
      keyId(owner, "fake-one"), owner.id());
    assertThat(error(explain(browser, "fake-two"))).isEqualTo("AI_SAVED_KEY_UNAVAILABLE");
    // To another owner.
    Owner other = enabledOwner();
    Signed theirs = savedKey(other);
    jdbc.update("UPDATE account_ai_keys SET sealed_key = ?, key_id = ? WHERE owner_id = ?", one,
      keyId(owner, "fake-one"), other.id());
    assertThat(error(explain(theirs, "fake-one"))).isEqualTo("AI_SAVED_KEY_UNAVAILABLE");
    // Another version, and an old envelope after removing and saving again.
    jdbc.update("UPDATE account_ai_keys SET row_version = 2 WHERE owner_id = ? AND provider_id = 'fake-one'",
      owner.id());
    assertThat(error(explain(browser, "fake-one"))).isEqualTo("AI_SAVED_KEY_UNAVAILABLE");
    send(browserPost(remove("fake-one"), browser, json()));
    assertThat(save(browser, "fake-one", KEY).getStatus()).isEqualTo(200);
    jdbc.update("UPDATE account_ai_keys SET sealed_key = ? WHERE owner_id = ? AND provider_id = 'fake-one'", one,
      owner.id());
    var refused = explain(browser, "fake-one");
    assertThat(refused.getStatus()).isEqualTo(503);
    assertThat(error(refused)).isEqualTo("AI_SAVED_KEY_UNAVAILABLE");
    assertThat(first.calls).hasValue(0);
    assertThat(second.calls).hasValue(0);
    // A key that can't be opened costs no use.
    assertThat(list(browser).path("confirmation").path("usesLeft").asInt()).isEqualTo(50);
    assertThat(two).isNotEmpty();
  }

  @Test
  void twoStepSignInOffDeletesTheKeysAndTurningItOnAgainNeverRevivesOne() throws Exception {
    Owner owner = enabledOwner();
    Signed browser = savedKey(owner);
    var disabled = send(browserPost(ApiPaths.ACCOUNT_SECOND_FACTOR_DISABLE, browser,
      json().put("password", PASSWORD).put("code", nextCode(owner))));
    assertThat(disabled.getStatus()).isEqualTo(200);
    assertThat(rows(owner)).isZero();
    assertThat(confirmations(owner)).isZero();
    // A previous release turns it off without knowing about saved keys, and on again.
    Owner again = enabledOwner();
    savedKey(again);
    byte[] sealed = sealed(again, "fake-one");
    jdbc.update("UPDATE account_second_factor SET confirmed_at = ? WHERE owner_id = ?",
      CLOCK.instant().plusSeconds(5).atOffset(ZoneOffset.UTC), again.id());
    Signed later = browserSignIn(again);
    assertThat(list(later).path("keys")).isEmpty();
    assertThat(error(confirm(later, json().put("code", nextCode(again))))).isEqualTo("AI_SAVED_KEY_MISSING");
    assertThat(error(explain(later, "fake-one"))).isEqualTo("AI_SAVED_KEY_MISSING");
    assertThat(sealed).isNotEmpty();
    assertThat(SavedAiKeyTestAccess.removeUnusable(savedKeys)).isPositive();
    assertThat(rows(again)).isZero();
    // Turning it on starts with none, too.
    Owner third = owner();
    jdbc.update(
      "INSERT INTO account_ai_keys (owner_id, provider_id, key_id, sealed_key, row_version, "
        + "second_factor_confirmed_at, saved_at) VALUES (?, 'fake-one', ?, ?, 1, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)",
      third.id(), UUID.randomUUID(), sealed);
    enable(third);
    assertThat(rows(third)).isZero();
    // Deleting the account row takes its keys with it.
    Owner gone = enabledOwner();
    savedKey(gone);
    jdbc.update("DELETE FROM users WHERE id = ?", gone.id());
    assertThat(rows(gone)).isZero();
    assertThat(first.calls).hasValue(0);
  }

  @Test
  void aKeyNobodyUsedForNinetyDaysIsDeleted() throws Exception {
    Owner unused = enabledOwner();
    savedKey(unused);
    Owner used = enabledOwner();
    savedKey(used);
    OffsetDateTime longAgo = CLOCK.instant().minus(Duration.ofDays(91)).atOffset(ZoneOffset.UTC);
    jdbc.update("UPDATE account_ai_keys SET saved_at = ? WHERE owner_id IN (?, ?)", longAgo, unused.id(), used.id());
    jdbc.update("UPDATE account_ai_keys SET last_used_at = ? WHERE owner_id = ?",
      CLOCK.instant().minus(Duration.ofDays(89)).atOffset(ZoneOffset.UTC), used.id());
    SavedAiKeyTestAccess.removeUnusable(savedKeys);
    assertThat(rows(unused)).isZero();
    assertThat(rows(used)).isEqualTo(1);
  }

  @Test
  void aProvidersLaterRefusalIsMarkedAndClearedOnlyOnTheKeyThatWasUsed() throws Exception {
    Owner owner = enabledOwner();
    Signed browser = savedKey(owner);
    first.failure = AiFailure.Code.AI_PROVIDER_AUTH_FAILED;
    assertThat(explain(browser, "fake-one").getStatus()).isEqualTo(502);
    assertThat(list(browser).path("keys").get(0).path("refusedAt").isNull()).isFalse();
    assertThat(events(owner, "AI_KEY_USE", "ERROR")).isPositive();
    first.failure = null;
    assertThat(explain(browser, "fake-one").getStatus()).isEqualTo(200);
    assertThat(list(browser).path("keys").get(0).path("refusedAt").isNull()).isTrue();
    // Replaced while the provider answers: the late refusal says nothing about the new key.
    first.failure = AiFailure.Code.AI_PROVIDER_AUTH_FAILED;
    during(() -> assertThat(save(browser, "fake-one", OTHER_KEY).getStatus()).isEqualTo(200));
    assertThat(explain(browser, "fake-one").getStatus()).isEqualTo(502);
    assertThat(list(browser).path("keys").get(0).path("refusedAt").isNull()).isTrue();
    // Another failure is not a refusal.
    first.failure = AiFailure.Code.AI_TIMEOUT;
    assertThat(explain(browser, "fake-one").getStatus()).isEqualTo(504);
    assertThat(list(browser).path("keys").get(0).path("refusedAt").isNull()).isTrue();
  }

  @Test
  void keysOfOwnersWhoUseThemTogetherNeverMix() throws Exception {
    Owner one = enabledOwner();
    Owner two = enabledOwner();
    Signed first = savedKey(one);
    Signed second = confirm(browserSignIn(two), two, true);
    assertThat(save(second, "fake-two", OTHER_KEY).getStatus()).isEqualTo(200);
    for (int i = 0; i < 5; i++) {
      var statuses = together(() -> explain(first, "fake-one").getStatus(),
        () -> explain(second, "fake-two").getStatus());
      assertThat(statuses).containsExactly(200, 200);
      assertThat(this.first.lastKey).isEqualTo(KEY);
      assertThat(this.second.lastKey).isEqualTo(OTHER_KEY);
    }
  }

  /** What ends a session, a key or a confirmation while the provider answers: that call finishes, the next is refused. */
  @Test
  void aChangeDuringACallHoldsForTheNextOneAndNeverBringsAKeyBack() throws Exception {
    Owner removing = enabledOwner();
    Signed removed = savedKey(removing);
    during(() -> assertThat(send(browserPost(remove("fake-one"), removed, json())).getStatus()).isEqualTo(200));
    assertThat(explain(removed, "fake-one").getStatus()).isEqualTo(200);
    assertThat(rows(removing)).isZero();
    assertThat(error(explain(removed, "fake-one"))).isEqualTo("AI_SAVED_KEY_MISSING");

    Owner leaving = enabledOwner();
    Signed gone = savedKey(leaving);
    during(() -> assertThat(signOut(gone).getStatus()).isEqualTo(204));
    assertThat(explain(gone, "fake-one").getStatus()).isEqualTo(200);
    assertThat(explain(gone, "fake-one").getStatus()).isEqualTo(401);
    assertThat(rows(leaving)).isEqualTo(1);

    Owner turningOff = enabledOwner();
    Signed off = savedKey(turningOff);
    first.failure = AiFailure.Code.AI_PROVIDER_AUTH_FAILED;
    during(() -> assertThat(send(browserPost(ApiPaths.ACCOUNT_SECOND_FACTOR_DISABLE, off,
      json().put("password", PASSWORD).put("code", nextCode(turningOff)))).getStatus()).isEqualTo(200));
    assertThat(explain(off, "fake-one").getStatus()).isEqualTo(502);
    assertThat(rows(turningOff)).as("the late refusal writes no row").isZero();
    first.failure = null;

    Owner changing = enabledOwner();
    Signed changed = savedKey(changing);
    during(() -> assertThat(changePassword(changed, PASSWORD, "Another synthetic passphrase!43").getStatus())
      .isEqualTo(200));
    assertThat(explain(changed, "fake-one").getStatus()).isEqualTo(200);
    assertThat(confirmations(changing)).isZero();
    assertThat(explain(changed, "fake-one").getStatus()).isEqualTo(401);
    assertThat(first.calls).hasValue(4);
  }

  @Test
  void signingOutEverywhereOrWithTheBearerEndsEveryConfirmation() throws Exception {
    Owner owner = enabledOwner();
    Signed browser = savedKey(owner);
    assertThat(confirmations(owner)).isEqualTo(1);
    assertThat(send(post(ApiPaths.AUTH_LOGOUT).header("Authorization", "Bearer " + owner.token())).getStatus())
      .isEqualTo(200);
    assertThat(confirmations(owner)).isZero();
    assertThat(error(explain(browser, "fake-one"))).isEqualTo("AI_KEY_CONFIRMATION_REQUIRED");
    Signed again = confirm(browser, owner, false);
    assertThat(send(control(post(ApiPaths.BROWSER_LOGOUT_ALL)).header("Cookie", again.cookie())
      .header(BrowserCsrfComponents.HEADER, again.csrf()).content(json().put("currentPassword", PASSWORD).toString()))
      .getStatus()).isEqualTo(204);
    assertThat(confirmations(owner)).isZero();
    assertThat(rows(owner)).isEqualTo(1);
    assertThat(first.calls).hasValue(0);
  }

  @Test
  void aBackupLeavesTheSavedKeyOutAndRestoringItLeavesTheKeyAsItIs() throws Exception {
    Owner owner = enabledOwner();
    Signed browser = savedKey(owner);
    UUID saved = keyId(owner, "fake-one");
    assertThat(
      send(browserPost(ApiPaths.VAULT_ITEMS, browser, json().put("label", "Item").put("password", ITEM))).getStatus())
      .isEqualTo(200);
    ObjectNode all = json().put("destination", "keynest").put("scope", "all");
    String snapshot = body(send(browserPost(ApiPaths.VAULT_EXPORT_PREVIEW, browser, all))).path("snapshot").asText();
    String phrase = "Synthetic backup passphrase!42";
    var file = send(browserPost(ApiPaths.VAULT_EXPORT_DOWNLOAD, browser,
      all.put("snapshot", snapshot).put("accountPassword", PASSWORD).put("backupPassphrase", phrase)));
    assertThat(file.getStatus()).isEqualTo(200);
    String content = new EncryptedVaultBackup().decrypt(file.getContentAsByteArray(), phrase.toCharArray()).toString();
    assertThat(content).contains("Item").doesNotContain(KEY, "fake-one", saved.toString());

    ObjectNode restore = json().put("file", java.util.Base64.getEncoder().encodeToString(file.getContentAsByteArray()))
      .put("backupPassphrase", phrase);
    var plan = send(browserPost(ApiPaths.VAULT_RESTORE_PREVIEW, browser, restore));
    assertThat(plan.getStatus()).isEqualTo(200);
    assertThat(send(browserPost(ApiPaths.VAULT_RESTORE_APPLY, browser,
      restore.put("accountPassword", PASSWORD).put("planId", body(plan).path("planId").asText()))).getStatus())
      .isEqualTo(200);
    assertThat(rows(owner)).isEqualTo(1);
    assertThat(keyId(owner, "fake-one")).isEqualTo(saved);
    assertThat(explain(browser, "fake-one").getStatus()).isEqualTo(200);
  }

  @Test
  void everyRouteAnswersNoStoreAndATooLongBodyIsRefusedInItsOwnShape() throws Exception {
    Owner owner = enabledOwner();
    Signed browser = savedKey(owner);
    for (var answer : List.of(send(browserGet(ApiPaths.ACCOUNT_AI_KEYS, browser)),
      send(browserGet(ApiPaths.ACCOUNT_AI_KEYS, new Signed("", ""))),
      send(browserPost(remove("Not-a-provider"), browser, json())),
      send(browserPost(ApiPaths.ACCOUNT_AI_KEYS_CONFIRM, browser, json().put("nothing", "x"))))) {
      assertThat(answer.getHeader("Cache-Control")).contains("no-store");
      assertThat(answer.getContentAsString()).doesNotContain(KEY);
    }
    for (String path : List.of(ApiPaths.ACCOUNT_AI_KEYS, ApiPaths.ACCOUNT_AI_KEYS_CONFIRM)) {
      var tooLong = send(browserPost(path, browser, json().put("providerId", "x".repeat(500_000))));
      assertThat(tooLong.getStatus()).isEqualTo(413);
      assertThat(error(tooLong)).isEqualTo("AI_KEY_REQUEST_TOO_LARGE");
    }
  }

  // ---- helpers -------------------------------------------------------------------------------------------------------

  record Owner(UUID id, String email, String secret, String token, List<String> recovery) {
  }

  record Signed(String cookie, String csrf) {
  }

  private record BrowserStart(String bootCookie, String csrf, String challenge, JsonNode json) {
  }

  @FunctionalInterface
  private interface Step {
    void run() throws Exception;
  }

  /** Runs {@code step} once, while the first provider answers the next call. */
  private void during(Step step) {
    first.during = () -> {
      first.during = () -> {
      };
      try {
        step.run();
      } catch (Exception failure) {
        throw new IllegalStateException(failure);
      }
    };
  }

  private MockHttpServletResponse signOut(Signed browser) throws Exception {
    return send(control(post(ApiPaths.BROWSER_LOGOUT)).header("Cookie", browser.cookie())
      .header(BrowserCsrfComponents.HEADER, browser.csrf()).content("{}"));
  }

  /** A confirmed browser session of the owner with {@link #KEY} saved for the first provider. */
  private Signed savedKey(Owner owner) throws Exception {
    Signed browser = confirm(browserSignIn(owner), owner, true);
    assertThat(save(browser, "fake-one", KEY).getStatus()).isEqualTo(200);
    return browser;
  }

  private MockHttpServletResponse save(Signed browser, String provider, String key) throws Exception {
    return send(browserPost(ApiPaths.ACCOUNT_AI_KEYS, browser, json().put("providerId", provider))
      .header("X-Keynest-AI-Key", key));
  }

  private MockHttpServletResponse explain(Signed browser, String provider) throws Exception {
    return send(browserPost(ApiPaths.AI_EXPLAIN, browser,
      json().put("providerId", provider).put("policyId", POLICY).put("savedKey", true)));
  }

  private MockHttpServletResponse suggest(Signed browser, String provider) throws Exception {
    return send(browserPost(ApiPaths.AI_RULES_SUGGEST, browser,
      json().put("providerId", provider).put("text", "At least 8 characters.").put("savedKey", true)));
  }

  private JsonNode list(Signed browser) throws Exception {
    var answer = send(browserGet(ApiPaths.ACCOUNT_AI_KEYS, browser));
    assertThat(answer.getStatus()).isEqualTo(200);
    return body(answer);
  }

  private MockHttpServletResponse confirm(Signed browser, ObjectNode content) throws Exception {
    return send(browserPost(ApiPaths.ACCOUNT_AI_KEYS_CONFIRM, browser, content));
  }

  private Signed confirm(Signed browser, Owner owner, boolean toSave) throws Exception {
    ObjectNode content = json().put("code", nextCode(owner));
    if (toSave)
      content.put("password", PASSWORD);
    var answer = confirm(browser, content);
    assertThat(answer.getContentAsString()).contains("csrf");
    assertThat(answer.getStatus()).isEqualTo(200);
    return signed(answer);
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

  private int rows(Owner owner) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM account_ai_keys WHERE owner_id = ?", Integer.class, owner.id());
  }

  private int confirmations(Owner owner) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM browser_session_ai_confirmations WHERE owner_id = ?",
      Integer.class, owner.id());
  }

  private int wrongAnswers(Owner owner) {
    return jdbc.queryForObject("SELECT ai_key_wrong_answers FROM account_second_factor WHERE owner_id = ?",
      Integer.class, owner.id());
  }

  private byte[] sealed(Owner owner, String provider) {
    return jdbc.queryForObject("SELECT sealed_key FROM account_ai_keys WHERE owner_id = ? AND provider_id = ?",
      byte[].class, owner.id(), provider);
  }

  private UUID keyId(Owner owner, String provider) {
    return jdbc.queryForObject("SELECT key_id FROM account_ai_keys WHERE owner_id = ? AND provider_id = ?", UUID.class,
      owner.id(), provider);
  }

  /** The digest of the owner's newest browser session. */
  private String digest(Owner owner) {
    return jdbc.queryForObject("SELECT token_digest FROM auth_sessions WHERE user_id = ? AND transport_kind = "
      + "'BROWSER_COOKIE' ORDER BY expires_at DESC FETCH FIRST 1 ROWS ONLY", String.class, owner.id());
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
    String email = "saved-key-" + id + "@example.invalid";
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

  private Signed browserSignInWithRecoveryCode(Owner owner, int index) throws Exception {
    var signedIn = send(browserFinish(browserPassword(owner.email()), "recoveryCode", owner.recovery().get(index)));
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

  private static String remove(String provider) {
    return ApiPaths.ACCOUNT_AI_KEYS + "/" + provider + "/remove";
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
