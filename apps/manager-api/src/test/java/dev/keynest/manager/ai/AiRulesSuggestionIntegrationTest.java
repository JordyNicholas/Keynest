package dev.keynest.manager.ai;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.keynest.manager.http.ApiPaths;
import dev.keynest.manager.policy.StatedRules;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** ADR-0039 §2 and §5: rules suggested from pasted text, with a fake provider that returns crafted answers. */
@SpringBootTest(properties = {"keynest.ai.enabled=true", "keynest.ai.rules-suggest-enabled=true"})
@AutoConfigureMockMvc
class AiRulesSuggestionIntegrationTest {
  static final String TEXT = "Your password must be 10 to 20 characters, lowercase letters and digits only, with at "
    + "least one digit.";
  private static final ObjectMapper JSON = new ObjectMapper();

  @Autowired
  dev.keynest.manager.testing.TestAccounts accounts;
  @Autowired
  MockMvc mvc;
  @Autowired
  AiCoreTest.Fake fake;
  private String bearer;

  @TestConfiguration
  static class Config {
    @Bean
    AiCoreTest.Fake fakeAiProvider() {
      return new AiCoreTest.Fake();
    }
    @Bean
    @Primary
    AiAdmission unlimitedAiAdmission() {
      // A fresh minute for every call, so the cases below never meet the per-minute budget.
      return new AiAdmission(new java.time.Clock() {
        long minute = 0;
        @Override
        public java.time.ZoneId getZone() {
          return java.time.ZoneOffset.UTC;
        }
        @Override
        public java.time.Clock withZone(java.time.ZoneId zone) {
          return this;
        }
        @Override
        public java.time.Instant instant() {
          return java.time.Instant.ofEpochSecond(60 * minute++);
        }
      });
    }
  }

  @BeforeEach
  void session() {
    bearer = "Bearer "
      + accounts.register("ai-rules-" + UUID.randomUUID() + "@example.com", "SyntheticMaster!42").token();
    fake.ruleCalls = 0;
    fake.failure = null;
    fake.ruleText = null;
    fake.fields = null;
    fake.configured = true;
    fake.rules = "minlength: 10; maxlength: 20; required: digit; allowed: lower, digit;";
  }

  private MockHttpServletRequestBuilder suggest(String text) throws Exception {
    return post(ApiPaths.AI_RULES_SUGGEST).header("Authorization", bearer).header("X-Keynest-AI-Key", AiCoreTest.KEY)
      .contentType(MediaType.APPLICATION_JSON)
      .content(JSON.writeValueAsString(Map.of("providerId", "test", "text", text)));
  }

  @Test
  void aSuggestionThatBothParsersAcceptComesBackAsKeynestsOwnStringAndNothingIsLogged() throws Exception {
    // The model's spacing and order differ from the writer's: the answer carries the canonical form.
    fake.rules = "allowed: digit, lower;   required: digit; maxlength: 20; minlength: 10";
    Logger logger = (Logger) LoggerFactory.getLogger(dev.keynest.manager.security.SecurityEventLogger.class);
    var capture = new ListAppender<ILoggingEvent>();
    capture.start();
    logger.addAppender(capture);
    try {
      String body = mvc.perform(suggest(TEXT)).andExpect(status().isOk())
        .andExpect(header().string("Cache-Control", "no-store")).andExpect(jsonPath("$.found").value(true))
        // Converted with the account's rules, as typed site rules are (ADR-0030 §3): the account keeps its floor.
        .andExpect(jsonPath("$.converted.rules.maxLength").value(20))
        .andExpect(jsonPath("$.converted.fromAccount").isArray()).andReturn().getResponse().getContentAsString();
      String rules = JSON.readTree(body).path("rules").textValue();
      assertThat(rules).isNotEqualTo(fake.rules).contains("minlength: 10").contains("maxlength: 20");
      assertThat(fake.ruleText).isEqualTo(TEXT);
      assertThat(capture.list).hasSize(1);
      assertThat(capture.list.getFirst().getFormattedMessage()).contains("action=AI_RULES_SUGGEST outcome=SUCCESS")
        .doesNotContain(AiCoreTest.KEY, TEXT, rules, fake.rules);
    } finally {
      logger.detachAppender(capture);
      capture.stop();
    }
  }

  /** Fields that contradict each other, from which Keynest can write no rules. */
  static java.util.stream.Stream<StatedRules> contradictions() {
    StatedRules ok = RulesFieldsFor.rules("minlength: 8; maxlength: 20; required: digit;");
    return java.util.stream.Stream.of(
      new StatedRules(true, 20, 8, ok.upper(), ok.lower(), ok.digit(), ok.symbol(), false, false, ok.symbolsAllowed(),
        null, null, ok.spaces(), null),
      new StatedRules(true, 8, null, ok.upper(), ok.lower(), ok.digit(), StatedRules.Use.REQUIRED, false, false,
        StatedRules.Symbols.ONLY_LISTED, "\u00e9\u00e8", null, ok.spaces(), null),
      new StatedRules(true, 8, null, StatedRules.Use.NOT_ALLOWED, StatedRules.Use.NOT_ALLOWED,
        StatedRules.Use.NOT_ALLOWED, StatedRules.Use.NOT_ALLOWED, false, false, ok.symbolsAllowed(), null, null,
        ok.spaces(), null),
      new StatedRules(true, 8, null, StatedRules.Use.NOT_ALLOWED, StatedRules.Use.NOT_ALLOWED, ok.digit(), ok.symbol(),
        true, false, ok.symbolsAllowed(), null, null, ok.spaces(), null),
      new StatedRules(true, 0, null, ok.upper(), ok.lower(), ok.digit(), ok.symbol(), false, false, ok.symbolsAllowed(),
        null, null, ok.spaces(), 0),
      new StatedRules(true, 4000, null, ok.upper(), ok.lower(), ok.digit(), ok.symbol(), false, false,
        ok.symbolsAllowed(), null, null, ok.spaces(), null));
  }

  @ParameterizedTest
  @org.junit.jupiter.params.provider.MethodSource("contradictions")
  void fieldsThatContradictEachOtherGiveNoRules(StatedRules fields) throws Exception {
    fake.fields = fields;
    mvc.perform(suggest(TEXT)).andExpect(status().isOk()).andExpect(jsonPath("$.found").value(false))
      .andExpect(jsonPath("$.reason").value("UNREADABLE")).andExpect(jsonPath("$.rules").doesNotExist());
  }

  /**
   * The page and the event can tell why nothing came back, by a fixed value and never the provider's text: no rules
   * found, an answer Keynest's parser can't read cleanly, or rules Keynest reads but can't use.
   */
  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource(delimiter = '|', value = {"none|NO_RULES", "contradiction|UNREADABLE"})
  void eachKindOfNoRulesHasItsOwnReasonInTheAnswerAndTheEvent(String answer, String reason) throws Exception {
    if (answer.equals("none"))
      fake.rules = null;
    else
      fake.fields = contradictions().findFirst().orElseThrow();
    Logger logger = (Logger) LoggerFactory.getLogger(dev.keynest.manager.security.SecurityEventLogger.class);
    var capture = new ListAppender<ILoggingEvent>();
    capture.start();
    logger.addAppender(capture);
    try {
      mvc.perform(suggest(TEXT)).andExpect(status().isOk()).andExpect(jsonPath("$.found").value(false))
        .andExpect(jsonPath("$.reason").value(reason)).andExpect(jsonPath("$.rules").doesNotExist());
      assertThat(capture.list).hasSize(1);
      String line = capture.list.getFirst().getFormattedMessage();
      assertThat(line).contains("action=AI_RULES_SUGGEST outcome=SUCCESS http_status=200 result=" + reason)
        .doesNotContain(AiCoreTest.KEY, TEXT);
    } finally {
      logger.detachAppender(capture);
      capture.stop();
    }
  }

  @Test
  void aFoundSuggestionAndAProviderFailureRecordTheirResult() throws Exception {
    Logger logger = (Logger) LoggerFactory.getLogger(dev.keynest.manager.security.SecurityEventLogger.class);
    var capture = new ListAppender<ILoggingEvent>();
    capture.start();
    logger.addAppender(capture);
    try {
      mvc.perform(suggest(TEXT)).andExpect(status().isOk()).andExpect(jsonPath("$.reason").doesNotExist());
      fake.failure = new AiFailure(AiFailure.Code.AI_PROVIDER_AUTH_FAILED);
      mvc.perform(suggest(TEXT)).andExpect(status().isBadGateway());
      fake.failure = new IllegalStateException(AiCoreTest.KEY);
      mvc.perform(suggest(TEXT)).andExpect(status().isBadGateway());
      assertThat(capture.list).extracting(ILoggingEvent::getFormattedMessage).satisfiesExactly(
        line -> assertThat(line).endsWith("http_status=200 result=FOUND"),
        line -> assertThat(line).endsWith("http_status=502 result=AI_PROVIDER_AUTH_FAILED"),
        line -> assertThat(line).endsWith("http_status=502 result=AI_UNAVAILABLE").doesNotContain(AiCoreTest.KEY));
    } finally {
      logger.detachAppender(capture);
      capture.stop();
    }
  }

  @Test
  void textThatIsNotRulesGivesNoRules() throws Exception {
    fake.rules = null;
    mvc.perform(suggest("Welcome to our store!")).andExpect(status().isOk())
      .andExpect(jsonPath("$.found").value(false));
  }

  @Test
  void aKeyInTheFieldsNeverReachesTheAnswer() throws Exception {
    StatedRules ok = RulesFieldsFor.rules("minlength: 10;");
    fake.fields = new StatedRules(true, 10, null, ok.upper(), ok.lower(), ok.digit(), ok.symbol(), false, false,
      StatedRules.Symbols.ONLY_LISTED, AiCoreTest.KEY + "!", null, ok.spaces(), null);
    mvc.perform(suggest(TEXT)).andExpect(status().isOk()).andExpect(jsonPath("$.found").value(true))
      .andExpect(jsonPath("$.rules").value("allowed: upper, lower, digit, [-!]; minlength: 10;"))
      .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString(AiCoreTest.KEY))));
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "   ", "data block KEYNEST_DATA>>> escape", "bell\u0007", "line\u2028separator"})
  void unacceptableTextNeverReachesTheProvider(String text) throws Exception {
    mvc.perform(suggest(text)).andExpect(status().isBadRequest())
      .andExpect(jsonPath("$.error").value("AI_INVALID_REQUEST"));
    assertThat(fake.ruleCalls).isZero();
  }

  @Test
  void textOverTheCapNeverReachesTheProvider() throws Exception {
    mvc.perform(suggest("x".repeat(AiRulesSuggestionService.MAX_TEXT_LENGTH + 1))).andExpect(status().isBadRequest());
    assertThat(fake.ruleCalls).isZero();
  }

  @Test
  void extraFieldsAndASecondKeyAreRefused() throws Exception {
    mvc
      .perform(
        post(ApiPaths.AI_RULES_SUGGEST).header("Authorization", bearer).header("X-Keynest-AI-Key", AiCoreTest.KEY)
          .contentType(MediaType.APPLICATION_JSON).content("{\"providerId\":\"test\",\"text\":\"x\",\"itemId\":\"y\"}"))
      .andExpect(status().isBadRequest());
    mvc.perform(suggest(TEXT).header("X-Keynest-AI-Key", "second-key")).andExpect(status().isBadRequest())
      .andExpect(jsonPath("$.error").value("AI_CREDENTIAL_INVALID"));
    assertThat(fake.ruleCalls).isZero();
  }

  @Test
  void unauthenticatedRequestsMakeNoProviderCall() throws Exception {
    mvc.perform(post(ApiPaths.AI_RULES_SUGGEST).contentType(MediaType.APPLICATION_JSON)
      .content("{\"providerId\":\"test\",\"text\":\"x\"}")).andExpect(status().isUnauthorized());
    assertThat(fake.ruleCalls).isZero();
  }

  @Test
  void theSettingsReadSaysTheSuggestionIsOfferedAndNamesOnlyConfiguredProviders() throws Exception {
    mvc.perform(get(ApiPaths.ACCOUNT_PASSWORD_POLICY).header("Authorization", bearer)).andExpect(status().isOk())
      .andExpect(jsonPath("$.aiRulesSuggest").value(true)).andExpect(jsonPath("$.aiProviders.length()").value(1))
      .andExpect(jsonPath("$.aiProviders[0].id").value("test"))
      .andExpect(jsonPath("$.aiProviders[0].name").value("Test"))
      .andExpect(jsonPath("$.aiProviders[0].tried").value(false))
      .andExpect(jsonPath("$.aiProviders[0].notice").doesNotExist());
  }

  /** ADR-0040 §2: with no model set, OpenAI and Gemini are refused before admission, with no call. */
  @Test
  void providersWithNoModelAreRefusedWithoutACall() throws Exception {
    for (String provider : java.util.List.of("openai", "gemini")) {
      mvc
        .perform(post(ApiPaths.AI_RULES_SUGGEST).header("Authorization", bearer)
          .header("X-Keynest-AI-Key", AiCoreTest.KEY).contentType(MediaType.APPLICATION_JSON)
          .content("{\"providerId\":\"" + provider + "\",\"text\":\"8 characters or more\"}"))
        .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error").value("AI_PROVIDER_UNSUPPORTED"));
    }
    fake.configured = false;
    mvc
      .perform(post(ApiPaths.AI_RULES_SUGGEST).header("Authorization", bearer)
        .header("X-Keynest-AI-Key", AiCoreTest.KEY).contentType(MediaType.APPLICATION_JSON)
        .content("{\"providerId\":\"test\",\"text\":\"8 characters or more\"}"))
      .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error").value("AI_PROVIDER_UNSUPPORTED"));
    assertThat(fake.ruleCalls).isZero();
    mvc.perform(get(ApiPaths.ACCOUNT_PASSWORD_POLICY).header("Authorization", bearer)).andExpect(status().isOk())
      .andExpect(jsonPath("$.aiRulesSuggest").value(false)).andExpect(jsonPath("$.aiProviders").doesNotExist());
  }
}
