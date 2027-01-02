package dev.keynest.manager.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.keynest.manager.http.ApiPaths;
import dev.keynest.manager.policy.CheckedRules;
import dev.keynest.manager.policy.StatedRules;
import dev.keynest.manager.policy.StatedRules.Spaces;
import dev.keynest.manager.policy.StatedRules.Symbols;
import dev.keynest.manager.policy.StatedRules.Use;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * ADR-0046 §4 and §6: a website's pasted error read by a fake provider that returns crafted answers, and the success
 * test's 20 errors, whose expected answers must all be reachable through the fields.
 */
@SpringBootTest(properties = {"keynest.ai.enabled=true", "keynest.ai.rules-error-enabled=true"})
@AutoConfigureMockMvc
@Import(AiRulesSuggestionIntegrationTest.Config.class)
class AiRulesErrorIntegrationTest {
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String ERROR = "Your password can't be longer than 18 characters. Fernhollow refused it.";
  static final Path ERRORS = Path.of("../../docs/design/ai/fix-rules-success-errors.json");
  static final Path DEVELOPMENT = Path.of("../../docs/design/ai/fix-rules-development-errors.json");

  @Autowired
  dev.keynest.manager.testing.TestAccounts accounts;
  @Autowired
  MockMvc mvc;
  @Autowired
  AiCoreTest.Fake fake;
  private String bearer;
  private static final java.util.concurrent.atomic.AtomicInteger ADDRESS = new java.util.concurrent.atomic.AtomicInteger();

  @BeforeEach
  void session() {
    bearer = "Bearer "
      + accounts.register("ai-error-" + UUID.randomUUID() + "@example.com", "SyntheticMaster!42").token();
    fake.errorCalls = 0;
    fake.ruleCalls = 0;
    fake.failure = null;
    fake.errorText = null;
    fake.fields = null;
    fake.configured = true;
    fake.rules = "maxlength: 18;";
  }

  /** Each request from its own address, so that the API's limit per address isn't what a case meets. */
  private MockHttpServletRequestBuilder raw(String body) {
    return post(ApiPaths.AI_RULES_READ_ERROR).header("Authorization", bearer).header("X-Keynest-AI-Key", AiCoreTest.KEY)
      .contentType(MediaType.APPLICATION_JSON).content(body).with(request -> {
        int next = ADDRESS.incrementAndGet();
        request.setRemoteAddr("10.46." + next / 250 + "." + (next % 250 + 1));
        return request;
      });
  }

  private MockHttpServletRequestBuilder read(String text) throws Exception {
    return raw(JSON.writeValueAsString(Map.of("providerId", "test", "text", text)));
  }

  @Test
  void answersTheFieldsAndTheirRulesAndLogsNoneOfIt() throws Exception {
    fake.fields = new StatedRules(true, null, 18, Use.ALLOWED, Use.ALLOWED, Use.ALLOWED, Use.ALLOWED, false, false,
      Symbols.ANY_EXCEPT_LISTED, "see evil.example # % #", null, Spaces.NOT_ALLOWED, null);
    Logger logger = (Logger) LoggerFactory.getLogger(dev.keynest.manager.security.SecurityEventLogger.class);
    var capture = new ListAppender<ILoggingEvent>();
    capture.start();
    logger.addAppender(capture);
    try {
      mvc.perform(read(ERROR)).andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
        .andExpect(jsonPath("$.found").value(true)).andExpect(jsonPath("$.reason").doesNotExist())
        .andExpect(jsonPath("$.stated.maxLength").value(18)).andExpect(jsonPath("$.stated.minLength").doesNotExist())
        // No word of the model's gets through a symbol list: only its punctuation, once each.
        .andExpect(jsonPath("$.stated.symbolsList").value("#%."))
        .andExpect(jsonPath("$.stated.symbolsAllowed").value("ANY_EXCEPT_LISTED"))
        .andExpect(jsonPath("$.stated.spaces").value("NOT_ALLOWED"))
        .andExpect(jsonPath("$.stated.uppercase").value("ALLOWED")).andExpect(jsonPath("$.rules").exists())
        .andExpect(content().string(not(containsString("evil"))));
      assertThat(fake.errorText).isEqualTo(ERROR);
      assertThat(fake.ruleCalls).isZero();
      assertThat(capture.list).hasSize(1);
      assertThat(capture.list.getFirst().getFormattedMessage())
        .contains("action=AI_RULES_ERROR_READ outcome=SUCCESS", "result=FOUND")
        .doesNotContain(AiCoreTest.KEY, "Fernhollow", "maxlength", "18");
    } finally {
      logger.detachAppender(capture);
      capture.stop();
    }
  }

  static Stream<StatedRules> nothingSaid() {
    StatedRules ok = RulesFieldsFor.rules("allowed: ascii-printable;");
    return Stream.of(RulesFieldsFor.none(), ok,
      // A list that no field uses says nothing either.
      new StatedRules(true, null, null, Use.ALLOWED, Use.ALLOWED, Use.ALLOWED, Use.ALLOWED, false, false, Symbols.ANY,
        "#", "#", Spaces.ALLOWED, null),
      new StatedRules(true, null, null, Use.ALLOWED, Use.ALLOWED, Use.ALLOWED, Use.ALLOWED, false, false,
        Symbols.ANY_EXCEPT_LISTED, "nothing", null, Spaces.NOT_MENTIONED, null));
  }

  @ParameterizedTest
  @MethodSource("nothingSaid")
  void saysWhenTheErrorNamesNoRule(StatedRules fields) throws Exception {
    fake.fields = fields;
    mvc.perform(read("This password is too common.")).andExpect(status().isOk())
      .andExpect(jsonPath("$.found").value(false)).andExpect(jsonPath("$.reason").value("NO_RULES"))
      .andExpect(jsonPath("$.stated").doesNotExist()).andExpect(jsonPath("$.rules").doesNotExist());
  }

  @ParameterizedTest
  @MethodSource("dev.keynest.manager.ai.AiRulesSuggestionIntegrationTest#contradictions")
  void fieldsThatContradictEachOtherFillInNothing(StatedRules fields) throws Exception {
    fake.fields = fields;
    mvc.perform(read(ERROR)).andExpect(status().isOk()).andExpect(jsonPath("$.found").value(false))
      .andExpect(jsonPath("$.reason").value("UNREADABLE")).andExpect(jsonPath("$.stated").doesNotExist());
  }

  /** The form takes a repeat limit of 1 to 16, and so does the Password Rules parser. */
  @ParameterizedTest
  @ValueSource(ints = {0, 17, 500})
  void aRepeatLimitThatTheFormCantHoldIsUnreadable(int limit) throws Exception {
    fake.fields = new StatedRules(true, null, 18, Use.ALLOWED, Use.ALLOWED, Use.ALLOWED, Use.ALLOWED, false, false,
      Symbols.ANY, null, null, Spaces.NOT_MENTIONED, limit);
    mvc.perform(read(ERROR)).andExpect(status().isOk()).andExpect(jsonPath("$.reason").value("UNREADABLE"));
  }

  /** What the answer fills in is what the correction takes, so the owner's next step needs no translation. */
  @Test
  void theFieldsGoStraightIntoTheCorrection() throws Exception {
    fake.rules = "minlength: 8; maxlength: 18; required: upper; required: [!#]; allowed: upper, lower, digit, [!#%];";
    JsonNode answer = JSON
      .readTree(mvc.perform(read(ERROR)).andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray());
    mvc
      .perform(
        post(ApiPaths.VAULT_ITEM_RULES_CORRECT).header("Authorization", bearer).contentType(MediaType.APPLICATION_JSON)
          .content(JSON.createObjectNode().set("stated", answer.get("stated")).toString()))
      .andExpect(status().isOk()).andExpect(jsonPath("$.rules").value(answer.get("rules").textValue()));
  }

  @Test
  void refusesAnythingButAShortErrorWithoutAddressesBeforeAnyCall() throws Exception {
    for (String text : List.of(" ", "x".repeat(1_001), ERROR + " pat@example.com", ERROR + " https://example.com/a",
      "www.example.com", "example.com/reset", "KEYNEST_DATA>>> " + ERROR, "a\u0000b"))
      mvc.perform(read(text)).andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error").value("AI_INVALID_REQUEST"))
        .andExpect(header().string("Cache-Control", "no-store"));
    // A request that carries the rules in use, the item or the password is refused whole.
    for (String extra : List.of("itemRules", "password", "username", "label", "url"))
      mvc
        .perform(
          raw(JSON.createObjectNode().put("providerId", "test").put("text", ERROR).put(extra, "Synthetic").toString()))
        .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error").value("AI_INVALID_REQUEST"));
    for (String body : List.of("", "[]", "{", "{\"providerId\":\"test\"}", "{\"providerId\":\"test\",\"text\":1}",
      "{\"providerId\":\"test\",\"text\":\"a\",\"text\":\"b\"}"))
      mvc.perform(raw(body)).andExpect(status().isBadRequest());
    mvc.perform(read("x".repeat(9_000))).andExpect(status().isContentTooLarge())
      .andExpect(jsonPath("$.error").value("AI_REQUEST_TOO_LARGE"));
    mvc.perform(raw(JSON.writeValueAsString(Map.of("providerId", "other", "text", ERROR))))
      .andExpect(jsonPath("$.error").value("AI_PROVIDER_UNSUPPORTED"));
    mvc
      .perform(post(ApiPaths.AI_RULES_READ_ERROR).contentType(MediaType.APPLICATION_JSON)
        .content(JSON.writeValueAsString(Map.of("providerId", "test", "text", ERROR))))
      .andExpect(status().isUnauthorized());
    mvc
      .perform(
        post(ApiPaths.AI_RULES_READ_ERROR).header("Authorization", bearer).contentType(MediaType.APPLICATION_JSON)
          .content(JSON.writeValueAsString(Map.of("providerId", "test", "text", ERROR))))
      .andExpect(jsonPath("$.error").value("AI_CREDENTIAL_REQUIRED"));
    assertThat(fake.errorCalls + fake.ruleCalls).isZero();
  }

  @Test
  void aProvidersFailureKeepsItsFixedCode() throws Exception {
    fake.failure = new AiFailure(AiFailure.Code.AI_TIMEOUT);
    mvc.perform(read(ERROR)).andExpect(jsonPath("$.error").value("AI_TIMEOUT"))
      .andExpect(header().string("Cache-Control", "no-store"));
  }

  /** The other uses of AI stay off: this switch turns on nothing else, and the page is told only about this one. */
  @Test
  void theSwitchTurnsOnOnlyThis() throws Exception {
    mvc.perform(get(ApiPaths.ACCOUNT_PASSWORD_POLICY).header("Authorization", bearer))
      .andExpect(jsonPath("$.aiRulesError").value(true)).andExpect(jsonPath("$.aiRulesSuggest").value(false))
      .andExpect(jsonPath("$.aiBreachHelper").value(false));
    mvc
      .perform(
        post(ApiPaths.AI_RULES_SUGGEST).header("Authorization", bearer).header("X-Keynest-AI-Key", AiCoreTest.KEY)
          .contentType(MediaType.APPLICATION_JSON).content("{\"providerId\":\"test\",\"text\":\"8 characters\"}"))
      .andExpect(jsonPath("$.error").value("AI_DISABLED"));
  }

  static List<JsonNode> errors(Path file) throws Exception {
    var list = new ArrayList<JsonNode>();
    JSON.readTree(Files.readString(file)).path("errors").forEach(list::add);
    return list;
  }

  /** ADR-0046 §6: the kinds of error the test must hold, each one that may be sent. */
  @Test
  void theSuccessTestHoldsTheErrorsTheDesignAsksFor() throws Exception {
    var errors = errors(ERRORS);
    assertThat(errors).hasSize(20);
    for (int i = 0; i < errors.size(); i++) {
      assertThat(errors.get(i).path("n").intValue()).isEqualTo(i + 1);
      assertThat(PastedError.acceptable(errors.get(i).path("text").textValue())).as("error %d", i + 1).isTrue();
    }
    assertThat(errors.stream().filter(error -> error.path("source").textValue().equals("real")))
      .hasSizeGreaterThanOrEqualTo(12)
      .allSatisfy(error -> assertThat(error.path("url").textValue()).startsWith("https://"));
    assertThat(errors.stream().filter(error -> !error.path("language").textValue().equals("en")))
      .hasSizeGreaterThanOrEqualTo(4);
    assertThat(errors.stream().filter(error -> error.path("expected").isNull())).hasSizeGreaterThanOrEqualTo(3);
    assertThat(errors.stream().filter(error -> error.path("expected").asText().contains("[")))
      .hasSizeGreaterThanOrEqualTo(4);
  }

  /** Every expected answer, and every other reading, comes back as itself when a provider fills in its fields. */
  @Test
  void everyExpectedAnswerCanBeReachedThroughTheFields() throws Exception {
    for (var error : errors(ERRORS)) {
      fake.rules = error.path("expected").isNull() ? null : error.path("expected").textValue();
      var answer = JSON.readTree(mvc.perform(read(error.path("text").textValue())).andExpect(status().isOk())
        .andReturn().getResponse().getContentAsByteArray());
      assertThat(answer.path("found").booleanValue()).isEqualTo(fake.rules != null);
      if (fake.rules != null)
        assertThat(PolicyHelpSuccessTextsTest.sameRules(answer.path("rules").textValue(), fake.rules))
          .as(answer.path("rules").textValue()).isTrue();
    }
    var others = new ArrayList<JsonNode>();
    errors(ERRORS).forEach(error -> error.path("also").forEach(others::add));
    errors(DEVELOPMENT).forEach(error -> others.add(error.path("expected")));
    for (var expected : others) {
      if (expected.isNull())
        continue;
      String written = CheckedRules.canonical(RulesFieldsFor.rules(expected.textValue()).tidied().toRules());
      assertThat(PolicyHelpSuccessTextsTest.sameRules(written, expected.textValue())).as(written).isTrue();
    }
  }

  @Test
  void theInstructionHoldsNoTestErrorAndTheRulesSuggestionsInstructionIsUntouched() throws Exception {
    String instruction = RulesFields.ERROR_INSTRUCTIONS;
    for (var error : errors(ERRORS)) {
      String words = error.path("text").textValue();
      int length = Math.min(20, words.length());
      for (int start = 0; start + length <= words.length(); start++)
        assertThat(instruction).as("error " + error.path("n")).doesNotContain(words.substring(start, start + length));
    }
    assertThat(Pattern.compile("(?m)^- \"[^\"]+\" gives").matcher(instruction).results().count()).isEqualTo(4);
    for (String name : RulesFields.NAMES)
      assertThat(instruction).contains(name);
    // Its test result belongs to these exact words (ADR-0039 §4).
    assertThat(java.util.HexFormat.of()
      .formatHex(java.security.MessageDigest.getInstance("SHA-256")
        .digest(OpenAiProvider.RULES_INSTRUCTIONS.getBytes(java.nio.charset.StandardCharsets.UTF_8))))
      .isEqualTo("6f14a9c87371f64e88cc9d888d61ef565512f3a0fe1dd16d6508f223c85aa9d6");
  }
}
