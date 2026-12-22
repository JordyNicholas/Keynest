package dev.keynest.manager.vault;

import com.jayway.jsonpath.JsonPath;
import dev.keynest.manager.http.ApiPaths;
import dev.keynest.manager.testing.TestAccounts;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.is;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * ADR-0039 §1: the impact preview's counts match the health report taken after the same rules are saved, the preview
 * saves nothing, it answers counts only, and it shares the health report's admission.
 */
@SpringBootTest(properties = {"keynest.vault.anchor.enabled=true", "keynest.rate-limit.enabled=false"})
@AutoConfigureMockMvc
@ExtendWith(OutputCaptureExtension.class)
class PolicyImpactHttpIntegrationTest {
  private static final String MASTER = "MasterPassphrase!42";
  private static final String WEAK = "aabbccdd";
  private static final String LENIENT = """
    {"mode":"custom","rules":{
      "minLength":8,"maxLength":128,"minCategories":1,
      "requireUpper":false,"requireLower":false,"requireDigit":false,"requireSymbol":false,
      "excludeAmbiguous":false,"forbidWhitespace":false,"forbidUsernameSubstring":false,
      "bannedSubstrings":[],"bannedRegexes":[]
    }}
    """;
  private static final String DEFAULT = "{\"mode\":\"default\"}";

  @Autowired
  MockMvc mvc;
  @Autowired
  TestAccounts accounts;
  @Autowired
  VaultHealthAdmission admission;

  @Test
  void thePreviewMatchesTheReportAfterSavingAndSavesNothing(CapturedOutput output) throws Exception {
    String owner = register("impact");
    create(owner, "Strong", "https://three.example", null);
    String lenient = policy(owner, LENIENT);
    String first = create(owner, "First", "https://one.example", WEAK);
    create(owner, "Second", "https://two.example", WEAK);

    String answer = preview(owner, DEFAULT).andExpect(status().isOk())
      .andExpect(header().string("Cache-Control", "no-store")).andExpect(jsonPath("$.checkedCount", is(3)))
      .andExpect(jsonPath("$.failingNowCount", is(0))).andExpect(jsonPath("$.wouldFailCount", is(2)))
      .andExpect(jsonPath("$.uncheckedCount", is(0))).andReturn().getResponse().getContentAsString();
    assertThat(JsonPath.<java.util.Map<String, Integer>>read(answer, "$.byReason")).isNotEmpty()
      .allSatisfy((code, count) -> assertThat(code).startsWith("password."));
    assertThat(answer).doesNotContain(WEAK).doesNotContain(first).doesNotContain("First").doesNotContain("one.example");

    // Nothing was saved: the rules in force are still the lenient ones, and the report agrees.
    mvc.perform(get(ApiPaths.ACCOUNT_PASSWORD_POLICY).header("Authorization", "Bearer " + owner))
      .andExpect(jsonPath("$.id", is(lenient)));
    report(owner).andExpect(jsonPath("$.failsCurrentRules.length()", is(0)));

    // Saving the draft gives the report the preview predicted.
    policy(owner, DEFAULT);
    report(owner).andExpect(jsonPath("$.checkedCount", is(3)))
      .andExpect(jsonPath("$.failsCurrentRules.length()", is(2)));
    preview(owner, DEFAULT).andExpect(jsonPath("$.failingNowCount", is(2)))
      .andExpect(jsonPath("$.wouldFailCount", is(2))).andExpect(jsonPath("$.notAffectedCount", is(3)));
    assertThat(output.getAll()).doesNotContain(WEAK).doesNotContain("\"First\"");
  }

  /**
   * ADR-0039 §5: on a Vault with a listed site's item, an item with its own rules, an API token and an ordinary login,
   * each draft's preview predicts the health report taken after saving it, site rules off included.
   */
  @Test
  void eachDraftsPreviewMatchesTheReportAfterSavingIt() throws Exception {
    String owner = register("impact-parity");
    String shortPassword = "Kq7#Zt9!mW2$";
    String rules = "minlength: 8; maxlength: 12; required: lower; required: digit; allowed: ascii-printable;";
    create(owner, "Ordinary", "https://ordinary.example", null);
    item(owner, "{\"label\":\"Listed\",\"url\":\"https://devstore.cn\",\"password\":\"" + shortPassword + "\"}");
    item(owner, "{\"label\":\"Own\",\"url\":\"https://unlisted-example.org/signup\",\"password\":\"" + shortPassword
      + "\",\"itemRules\":\"" + rules + "\"}");
    item(owner, "{\"label\":\"Token\",\"kind\":\"api-token\",\"password\":\"synthetic-token-0123456789\"}");
    String reset = "{\"mode\":\"default\",\"siteRules\":true}";
    for (String draft : java.util.List.of("{\"siteRules\":false}", "{\"mode\":\"length-blocklist\"}", LENIENT,
      "{\"mode\":\"default\",\"siteRules\":false}")) {
      policy(owner, reset);
      String answer = preview(owner, draft).andExpect(status().isOk()).andExpect(jsonPath("$.checkedCount", is(4)))
        .andReturn().getResponse().getContentAsString();
      int wouldFail = JsonPath.read(answer, "$.wouldFailCount");
      int failingNow = JsonPath.read(answer, "$.failingNowCount");
      report(owner).andExpect(jsonPath("$.failsCurrentRules.length()", is(failingNow)));
      policy(owner, draft);
      report(owner).andExpect(jsonPath("$.failsCurrentRules.length()", is(wouldFail)));
    }
    // Site rules off turns off an item's own rules too (ADR-0032 §4), so both 12-character passwords now fall short
    // of the account's 16-character minimum; the ordinary login and the token are not affected.
    policy(owner, reset);
    preview(owner, "{\"siteRules\":false}").andExpect(jsonPath("$.failingNowCount", is(0)))
      .andExpect(jsonPath("$.wouldFailCount", is(2))).andExpect(jsonPath("$.notAffectedCount", is(2)));
    // A draft that changes only the expiry window affects no item.
    String expiry = LENIENT.replace("\"bannedRegexes\":[]", "\"bannedRegexes\":[],\"maxAgeDays\":30");
    policy(owner, LENIENT);
    preview(owner, expiry).andExpect(jsonPath("$.notAffectedCount", is(4)));
  }

  private void item(String token, String body) throws Exception {
    mvc.perform(post(ApiPaths.VAULT_ITEMS).header("Authorization", "Bearer " + token)
      .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isOk());
  }

  @Test
  void turningSiteRulesOffIsPreviewedToo() throws Exception {
    String owner = register("impact-site");
    create(owner, "Site", "https://site.example", null);
    preview(owner, "{\"siteRules\":false}").andExpect(status().isOk()).andExpect(jsonPath("$.checkedCount", is(1)));
  }

  @Test
  void aDraftThatCouldNotBeSavedIsRefusedTheSameWay() throws Exception {
    String owner = register("impact-invalid");
    preview(owner, "{}").andExpect(status().isBadRequest());
    preview(owner, "{\"mode\":\"custom\",\"rules\":{\"minLength\":2}}").andExpect(status().isBadRequest());
  }

  @Test
  void thePreviewSharesTheHealthReportsAdmission() throws Exception {
    var registered = accounts.register("impact-busy-" + UUID.randomUUID() + "@example.invalid", MASTER);
    try (var running = admission.acquire(registered.userId())) {
      preview(registered.token(), DEFAULT).andExpect(status().isTooManyRequests())
        .andExpect(header().string("Retry-After", "5")).andExpect(jsonPath("$.code", is("VAULT_HEALTH_BUSY")));
    }
    preview(registered.token(), DEFAULT).andExpect(status().isOk());
  }

  @Test
  void anUnauthenticatedPreviewIsRefused() throws Exception {
    mvc.perform(post(ApiPaths.ACCOUNT_PASSWORD_POLICY_PREVIEW).contentType(MediaType.APPLICATION_JSON).content(DEFAULT))
      .andExpect(status().isUnauthorized());
  }

  private ResultActions preview(String token, String settings) throws Exception {
    return mvc.perform(post(ApiPaths.ACCOUNT_PASSWORD_POLICY_PREVIEW).header("Authorization", "Bearer " + token)
      .contentType(MediaType.APPLICATION_JSON).content(settings));
  }

  private ResultActions report(String token) throws Exception {
    return mvc.perform(post(ApiPaths.VAULT_HEALTH).header("Authorization", "Bearer " + token))
      .andExpect(status().isOk());
  }

  private String policy(String token, String settings) throws Exception {
    return JsonPath.read(mvc
      .perform(put(ApiPaths.ACCOUNT_PASSWORD_POLICY).header("Authorization", "Bearer " + token)
        .contentType(MediaType.APPLICATION_JSON).content(settings))
      .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.id");
  }

  private String create(String token, String label, String url, String password) throws Exception {
    String secret = password == null ? "\"generate\":true" : "\"password\":\"" + password + "\"";
    return JsonPath.read(mvc
      .perform(
        post(ApiPaths.VAULT_ITEMS).header("Authorization", "Bearer " + token).contentType(MediaType.APPLICATION_JSON)
          .content("{\"label\":\"%s\",\"url\":\"%s\",\"username\":\"someone\",%s}".formatted(label, url, secret)))
      .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.id");
  }

  private String register(String prefix) {
    return accounts.register(prefix + "-" + UUID.randomUUID() + "@example.invalid", MASTER).token();
  }
}
