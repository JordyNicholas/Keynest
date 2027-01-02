package dev.keynest.manager.ai;

import dev.keynest.manager.http.ApiPaths;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * ADR-0039 §2: with the explanation on but the suggestion's own switch at its default (off), the route answers
 * {@code AI_DISABLED} without a provider call and the settings read doesn't offer it.
 */
@SpringBootTest(properties = "keynest.ai.enabled=true")
@AutoConfigureMockMvc
class AiRulesSuggestionDisabledIntegrationTest {
  @Autowired
  dev.keynest.manager.testing.TestAccounts accounts;
  @Autowired
  MockMvc mvc;
  @Autowired
  AiCoreTest.Fake fake;

  @TestConfiguration
  static class Config {
    @Bean
    AiCoreTest.Fake fakeAiProvider() {
      return new AiCoreTest.Fake();
    }
  }

  @Test
  void theSuggestionStaysOffUntilItsOwnSwitchIsOn() throws Exception {
    String bearer = "Bearer "
      + accounts.register("ai-off-" + UUID.randomUUID() + "@example.com", "SyntheticMaster!42").token();
    mvc
      .perform(post(ApiPaths.AI_RULES_SUGGEST).header("Authorization", bearer)
        .header("X-Keynest-AI-Key", AiCoreTest.KEY).contentType(MediaType.APPLICATION_JSON)
        .content("{\"providerId\":\"test\",\"text\":\"8 characters or more\"}"))
      .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.error").value("AI_DISABLED"));
    // ADR-0046 §1: reading a website's error has its own switch too.
    mvc
      .perform(post(ApiPaths.AI_RULES_READ_ERROR).header("Authorization", bearer)
        .header("X-Keynest-AI-Key", AiCoreTest.KEY).contentType(MediaType.APPLICATION_JSON)
        .content("{\"providerId\":\"test\",\"text\":\"At most 18 characters\"}"))
      .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.error").value("AI_DISABLED"));
    // ADR-0045 §6: the breach helper has its own switch too, for both of its routes.
    for (String path : java.util.List.of(ApiPaths.AI_BREACH_CLEAN, ApiPaths.AI_BREACH_READ))
      mvc
        .perform(post(path).header("Authorization", bearer).header("X-Keynest-AI-Key", AiCoreTest.KEY)
          .contentType(MediaType.APPLICATION_JSON).content("{\"providerId\":\"test\",\"text\":\"A notice\"}"))
        .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.error").value("AI_DISABLED"));
    assertThat(fake.ruleCalls + fake.errorCalls + fake.breachCalls).isZero();
    mvc.perform(get(ApiPaths.ACCOUNT_PASSWORD_POLICY).header("Authorization", bearer)).andExpect(status().isOk())
      .andExpect(jsonPath("$.aiRulesSuggest").value(false)).andExpect(jsonPath("$.aiBreachHelper").value(false))
      .andExpect(jsonPath("$.aiRulesError").value(false)).andExpect(jsonPath("$.aiProviders[0].id").value("test"));
  }
}
