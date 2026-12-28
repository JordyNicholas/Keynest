package dev.keynest.manager.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.keynest.manager.http.ApiPaths;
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

  @Test
  void everyExpectedAnswerPassesKeynestsChecksAndComesBackAsItself() throws Exception {
    for (var text : texts()) {
      var expected = text.path("expected");
      fake.rules = expected.isNull() ? null : expected.textValue();
      String body = mvc
        .perform(post(ApiPaths.AI_RULES_SUGGEST).header("Authorization", bearer)
          .header("X-Keynest-AI-Key", AiCoreTest.KEY).contentType(MediaType.APPLICATION_JSON).content(
            JSON.createObjectNode().put("providerId", "test").put("text", text.path("text").textValue()).toString()))
        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
      var answer = JSON.readTree(body);
      if (expected.isNull()) {
        assertThat(answer.path("found").booleanValue()).isFalse();
        assertThat(answer.path("reason").textValue()).isEqualTo("NO_RULES");
      } else {
        assertThat(answer.path("found").booleanValue()).as("text %d", text.path("n").intValue()).isTrue();
        assertThat(answer.path("rules").textValue()).as("text %d", text.path("n").intValue())
          .isEqualTo(expected.textValue());
      }
    }
  }

  @Test
  void theInstructionsHoldNoTestTextAndTheirExamplesAreCleanRules() throws Exception {
    String instructions = OpenAiProvider.RULES_INSTRUCTIONS;
    for (var text : texts()) {
      String start = text.path("text").textValue();
      assertThat(instructions).doesNotContain(start.substring(0, Math.min(40, start.length())));
      if (!text.path("expected").isNull())
        assertThat(instructions).doesNotContain(text.path("expected").textValue());
    }
    var examples = Pattern.compile("gives (.+;)\\n").matcher(instructions);
    int count = 0;
    while (examples.find()) {
      count++;
      var parsed = PasswordRulesParser.parse(examples.group(1));
      assertThat(parsed.notes()).as(examples.group(1)).isEmpty();
      assertThat(AiRulesSuggestionService.checked(examples.group(1))).as(examples.group(1)).isNotNull();
    }
    assertThat(count).isEqualTo(3);
  }
}
