package dev.keynest.manager.ai;

import dev.keynest.manager.http.ApiPaths;
import dev.keynest.manager.auth.AuthService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {"keynest.ai.enabled=false", "keynest.ai.rules-suggest-enabled=true",
  "keynest.ai.rules-error-enabled=true"})
@AutoConfigureMockMvc
@Import(AiExplanationIntegrationTest.Config.class)
class AiDisabledIntegrationTest {
  @org.springframework.beans.factory.annotation.Autowired
  dev.keynest.manager.testing.TestAccounts accounts;

  @Autowired
  MockMvc mvc;
  @Autowired
  AuthService auth;
  @Autowired
  AiCoreTest.Fake fake;

  @Test
  void defaultDisabledStateDoesNotCallProviderOrBreakCoreReadiness() throws Exception {
    var session = accounts.register("ai-off-" + UUID.randomUUID() + "@example.com", "SyntheticMaster!42");
    mvc
      .perform(post(ApiPaths.AI_EXPLAIN).header("Authorization", "Bearer " + session.token())
        .header("X-Keynest-AI-Key", AiCoreTest.KEY).contentType(MediaType.APPLICATION_JSON)
        .content("{\"providerId\":\"test\",\"policyId\":\"keynest.default.v1\"}"))
      .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.error").value("AI_DISABLED"));
    assertThat(fake.calls).isZero();
    // ADR-0039 §2: the suggestion is off whenever the AI features are, whatever its own switch says.
    mvc
      .perform(post(ApiPaths.AI_RULES_SUGGEST).header("Authorization", "Bearer " + session.token())
        .header("X-Keynest-AI-Key", AiCoreTest.KEY).contentType(MediaType.APPLICATION_JSON)
        .content("{\"providerId\":\"test\",\"text\":\"8 characters or more\"}"))
      .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.error").value("AI_DISABLED"));
    // ADR-0046 §1: so is reading a website's error.
    mvc
      .perform(post(ApiPaths.AI_RULES_READ_ERROR).header("Authorization", "Bearer " + session.token())
        .header("X-Keynest-AI-Key", AiCoreTest.KEY).contentType(MediaType.APPLICATION_JSON)
        .content("{\"providerId\":\"test\",\"text\":\"At most 18 characters\"}"))
      .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.error").value("AI_DISABLED"));
    assertThat(fake.ruleCalls + fake.errorCalls).isZero();
    mvc.perform(get("/actuator/health/readiness")).andExpect(status().isOk());
    mvc.perform(get(ApiPaths.VAULT_ITEMS).header("Authorization", "Bearer " + session.token()))
      .andExpect(status().isOk());
    mvc.perform(post(ApiPaths.TOOLS_GENERATE)).andExpect(status().isOk());
    mvc.perform(get(ApiPaths.ACCOUNT_PASSWORD_POLICY).header("Authorization", "Bearer " + session.token()))
      .andExpect(status().isOk()).andExpect(jsonPath("$.aiRulesSuggest").value(false))
      .andExpect(jsonPath("$.aiRulesError").value(false)).andExpect(jsonPath("$.aiProviders").doesNotExist());
  }
}
