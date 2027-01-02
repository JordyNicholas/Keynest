package dev.keynest.manager.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.keynest.manager.http.ApiPaths;
import dev.keynest.manager.policy.CheckedRules;
import dev.keynest.manager.policy.StatedRules;
import dev.keynest.policy.rules.PasswordRulesParser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * ADR-0039 §4: the success test's 20 texts. Every expected answer goes through the same checks a provider's answer
 * does and comes back as itself, so a miss in a run is the provider's, not the test's. The instructions sent to the
 * provider hold none of the texts, and their examples are rules Keynest reads cleanly.
 */
@SpringBootTest(properties = {"keynest.ai.enabled=true", "keynest.ai.rules-suggest-enabled=true"})
@AutoConfigureMockMvc
@Import(AiRulesSuggestionIntegrationTest.Config.class)
class PolicyHelpSuccessTextsTest {
  static final Path TEXTS = Path.of("../../docs/design/ai/policy-help-success-texts.json");
  private static final ObjectMapper JSON = new ObjectMapper();

  @Autowired
  dev.keynest.manager.testing.TestAccounts accounts;
  @Autowired
  MockMvc mvc;
  @Autowired
  AiCoreTest.Fake fake;
  private String bearer;

  @BeforeEach
  void session() {
    bearer = "Bearer "
      + accounts.register("ai-texts-" + UUID.randomUUID() + "@example.com", "SyntheticMaster!42").token();
    fake.failure = null;
    fake.configured = true;
  }

  static List<JsonNode> texts() throws Exception {
    var list = new ArrayList<JsonNode>();
    JSON.readTree(Files.readString(TEXTS)).path("texts").forEach(list::add);
    return list;
  }

  @Test
  void twentyNumberedTextsWithinTheLimit() throws Exception {
    var texts = texts();
    assertThat(texts).hasSize(20);
    for (int i = 0; i < texts.size(); i++) {
      var text = texts.get(i);
      assertThat(text.path("n").intValue()).isEqualTo(i + 1);
      assertThat(text.path("text").textValue()).isNotBlank();
      assertThat(AiRulesSuggestionService.acceptable(text.path("text").textValue())).as("text %d", i + 1).isTrue();
      assertThat(text.path("url").textValue()).startsWith("https://");
    }
  }

  /** Texts already used in a live run, kept as development cases. */
  static final Path DEVELOPMENT = Path.of("../../docs/design/ai/policy-help-development-texts.json");

  static List<JsonNode> development() throws Exception {
    var list = new ArrayList<JsonNode>();
    JSON.readTree(Files.readString(DEVELOPMENT)).path("texts").forEach(list::add);
    return list;
  }

  /** The same rules, whatever the order of the required groups: what the script counts as a match. */
  static boolean sameRules(String a, String b) {
    var x = PasswordRulesParser.parse(a).rules();
    var y = PasswordRulesParser.parse(b).rules();
    return x.allowed().equals(y.allowed())
      && java.util.Set.copyOf(x.required()).equals(java.util.Set.copyOf(y.required()))
      && java.util.Objects.equals(x.minLength(), y.minLength())
      && java.util.Objects.equals(x.maxLength(), y.maxLength())
      && java.util.Objects.equals(x.maxConsecutive(), y.maxConsecutive());
  }

  /**
   * ADR-0039 §7: every expected answer of the next run, and of the development texts, can be reached through the
   * fields at all: a provider that fills them in for it gets those rules back, through all of Keynest's checks.
   */
  @Test
  void everyExpectedAnswerCanBeReachedThroughTheFieldsAndPassesKeynestsChecks() throws Exception {
    for (var text : texts()) {
      var expected = text.path("expected");
      fake.rules = expected.isNull() ? null : expected.textValue();
      String body = mvc
        .perform(post(ApiPaths.AI_RULES_SUGGEST).header("Authorization", bearer)
          .header("X-Keynest-AI-Key", AiCoreTest.KEY).contentType(MediaType.APPLICATION_JSON).content(
            JSON.createObjectNode().put("providerId", "test").put("text", text.path("text").textValue()).toString()))
        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
      var answer = JSON.readTree(body);
      String site = text.path("site").textValue();
      if (expected.isNull()) {
        assertThat(answer.path("found").booleanValue()).as(site).isFalse();
        assertThat(answer.path("reason").textValue()).as(site).isEqualTo("NO_RULES");
      } else {
        assertThat(answer.path("found").booleanValue()).as(site).isTrue();
        assertThat(sameRules(answer.path("rules").textValue(), expected.textValue()))
          .as("%s: %s for %s", site, answer.path("rules").textValue(), expected.textValue()).isTrue();
      }
    }
    // The other readings and the development texts, through the fields and the parser checks without HTTP, so the
    // API's per-address limit isn't reached.
    var others = new ArrayList<JsonNode>();
    texts().forEach(text -> text.path("also").forEach(others::add));
    development().forEach(text -> others.add(text.path("expected")));
    for (var expected : others) {
      if (expected.isNull())
        continue;
      String written = CheckedRules.canonical(RulesFieldsFor.rules(expected.textValue()).toRules());
      assertThat(written).as(expected.textValue()).isNotNull();
      assertThat(sameRules(written, expected.textValue())).as("%s for %s", written, expected.textValue()).isTrue();
    }
  }

  @Test
  void theInstructionsHoldNoTestTextAndTheirExamplesGiveCleanRules() throws Exception {
    String instructions = OpenAiProvider.RULES_INSTRUCTIONS;
    for (var text : texts()) {
      String words = text.path("text").textValue();
      for (int start = 0; start + 30 <= words.length(); start += 15)
        assertThat(instructions).doesNotContain(words.substring(start, start + 30));
      if (!text.path("expected").isNull())
        assertThat(instructions).doesNotContain(text.path("expected").textValue());
    }
    assertThat(Pattern.compile("(?m)^- \"[^\"]+\" gives").matcher(instructions).results().count()).isEqualTo(3);
    StatedRules ok = RulesFieldsFor.rules("minlength: 8;");
    StatedRules first = new StatedRules(true, 12, 40, StatedRules.Use.REQUIRED, ok.lower(), ok.digit(), ok.symbol(),
      false, false, StatedRules.Symbols.ONLY_LISTED, "+=?", null, StatedRules.Spaces.NOT_MENTIONED, null);
    StatedRules second = new StatedRules(true, 10, null, ok.upper(), ok.lower(), StatedRules.Use.REQUIRED, ok.symbol(),
      false, false, StatedRules.Symbols.ANY_EXCEPT_LISTED, "<>&", null, StatedRules.Spaces.NOT_ALLOWED, null);
    assertThat(CheckedRules.canonical(first.toRules()))
      .isEqualTo("required: upper; allowed: upper, lower, digit, [+=?]; minlength: 12; maxlength: 40;");
    assertThat(CheckedRules.canonical(second.toRules()))
      .isEqualTo("required: digit; allowed: upper, lower, digit, [-!\"#$%'()*+,./:;=?@[\\^_`{|}~]]; minlength: 10;");
  }
}
