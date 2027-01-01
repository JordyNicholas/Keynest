package dev.keynest.manager.ai;

import dev.keynest.manager.http.ApiPaths;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;

import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.startsWith;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * ADR-0042 §3: every reviewed provider reaches Manager Web once the operator names it, in one fixed order, with its
 * model, label and data notice. The settings are the ones an operator writes.
 */
@SpringBootTest(properties = {"keynest.ai.enabled=true",
  "KEYNEST_AI_PROVIDERS=deepseek,kimi,openrouter,groq,mistral,anthropic,gemini,openai",
  "KEYNEST_AI_GROQ_MODEL=openai/gpt-oss-120b", "KEYNEST_AI_ANTHROPIC_MODEL=claude-opus-5"})
@AutoConfigureMockMvc
class AiHostedProvidersIntegrationTest {
  @Autowired
  dev.keynest.manager.testing.TestAccounts accounts;
  @Autowired
  MockMvc mvc;

  @Test
  void offersEveryNamedProviderWithItsModelAndNotice() throws Exception {
    String bearer = "Bearer "
      + accounts.register("ai-all-" + UUID.randomUUID() + "@example.com", "SyntheticMaster!42").token();
    mvc.perform(get(ApiPaths.ACCOUNT_PASSWORD_POLICY).header("Authorization", bearer)).andExpect(status().isOk())
      .andExpect(jsonPath("$.aiProviders[*].id",
        contains("openai", "anthropic", "gemini", "mistral", "groq", "openrouter", "kimi", "deepseek")))
      .andExpect(jsonPath("$.aiProviders[*].model",
        contains("gpt-6-luna", "claude-opus-5", "gemini-3.5-flash-lite", "mistral-small-2603", "openai/gpt-oss-120b",
          "openai/gpt-oss-20b", "kimi-k3.2-flash", "deepseek-flash")))
      .andExpect(jsonPath("$.aiProviders[*].tried", contains(false, false, true, false, false, false, false, false)))
      .andExpect(jsonPath("$.aiProviders[7].notice.place").value("China."))
      .andExpect(jsonPath("$.aiProviders[6].notice.terms", startsWith("https://platform.kimi.ai/")));
  }
}
