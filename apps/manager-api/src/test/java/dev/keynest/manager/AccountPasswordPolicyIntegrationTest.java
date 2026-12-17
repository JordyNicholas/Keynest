package dev.keynest.manager;

import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import java.util.UUID;
import static org.hamcrest.Matchers.is;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
class AccountPasswordPolicyIntegrationTest {
  private static final String SETTINGS = "/api/v1/account/password-policy";
  private static final String SETS = "\"allowed\":[\"lower\",\"digit\",{\"custom\":\"-_\"}],\"required\":[[\"digit\"],[{\"custom\":\"-_\"}]]";
  @Autowired
  MockMvc mvc;
  @Autowired
  org.springframework.jdbc.core.JdbcTemplate jdbc;

  @Test
  void customRulesAreSharedAndIsolatedAndExistingSecretsStayReadable() throws Exception {
    String alice = session();
    String bob = session();
    String item = JsonPath.read(mvc
      .perform(post("/api/v1/vault/items").header("Authorization", alice).contentType(MediaType.APPLICATION_JSON)
        .content("{\"label\":\"Retained item\",\"generate\":true}"))
      .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.id");
    String original = JsonPath
      .read(mvc.perform(post("/api/v1/vault/items/" + item + "/reveal").header("Authorization", alice))
        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.password");
    String custom = """
      {"mode":"custom","rules":{
        "minLength":8,"maxLength":128,"minCategories":1,
        "requireUpper":false,"requireLower":false,"requireDigit":false,"requireSymbol":false,
        "excludeAmbiguous":false,"forbidWhitespace":false,"forbidUsernameSubstring":false,
        "bannedSubstrings":[],"bannedRegexes":[]
      }}
      """;
    String policy = JsonPath.read(
      mvc.perform(put(SETTINGS).header("Authorization", alice).contentType(MediaType.APPLICATION_JSON).content(custom))
        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(),
      "$.id");
    mvc.perform(get("/api/v1/tools/policy").header("Authorization", alice)).andExpect(jsonPath("$.id", is(policy)))
      .andExpect(jsonPath("$.rules.minLength", is(8)));
    mvc.perform(get(SETTINGS).header("Authorization", bob)).andExpect(jsonPath("$.id", is("keynest.default.v1")));
    mvc.perform(post("/api/v1/tools/validate").header("Authorization", alice).contentType(MediaType.APPLICATION_JSON)
      .content("{\"password\":\"aabbccdd\"}")).andExpect(status().isOk()).andExpect(jsonPath("$.valid", is(true)));
    mvc.perform(post("/api/v1/tools/generate").header("Authorization", alice)).andExpect(status().isOk())
      .andExpect(jsonPath("$.policyId", is(policy)));
    mvc
      .perform(post("/api/v1/vault/items").header("Authorization", alice).contentType(MediaType.APPLICATION_JSON)
        .content("{\"label\":\"Custom\",\"password\":\"aabbccdd\"}"))
      .andExpect(status().isOk()).andExpect(jsonPath("$.policyId", is(policy)));
    mvc.perform(post("/api/v1/vault/items").header("Authorization", bob).contentType(MediaType.APPLICATION_JSON)
      .content("{\"label\":\"Default\",\"password\":\"aabbccdd\"}")).andExpect(status().isBadRequest());
    mvc.perform(post("/api/v1/vault/items/" + item + "/reveal").header("Authorization", alice))
      .andExpect(jsonPath("$.password", is(original))).andExpect(jsonPath("$.generation", is(1)));
    mvc
      .perform(put("/api/v1/vault/items/" + item).header("Authorization", alice).contentType(MediaType.APPLICATION_JSON)
        .content("{\"password\":\"aabbccdd\"}"))
      .andExpect(status().isOk()).andExpect(jsonPath("$.policyId", is(policy)));
    mvc.perform(put(SETTINGS).header("Authorization", alice).contentType(MediaType.APPLICATION_JSON)
      .content("{\"mode\":\"default\"}")).andExpect(status().isOk());
    mvc.perform(post("/api/v1/vault/items/" + item + "/reveal").header("Authorization", alice))
      .andExpect(status().isOk()).andExpect(jsonPath("$.password", is("aabbccdd")))
      // ADR-0025 §3: the password change raised the generation the reveal reports for the browser check.
      .andExpect(jsonPath("$.generation", is(2)));
    mvc.perform(post("/api/v1/tools/validate").header("Authorization", alice).contentType(MediaType.APPLICATION_JSON)
      .content("{\"password\":\"aabbccdd\",\"policyId\":\"" + policy + "\"}")).andExpect(status().isConflict());
  }

  @Test
  void policyEditingRequiresAuthenticationAndValidRules() throws Exception {
    mvc.perform(put(SETTINGS).contentType(MediaType.APPLICATION_JSON).content("{\"mode\":\"default\"}"))
      .andExpect(status().isUnauthorized());
    String bearer = session();
    mvc.perform(put(SETTINGS).header("Authorization", bearer).contentType(MediaType.APPLICATION_JSON)
      .content("{\"mode\":\"custom\",\"rules\":{\"minLength\":1}}")).andExpect(status().isBadRequest());
    mvc.perform(get(SETTINGS).header("Authorization", bearer)).andExpect(jsonPath("$.id", is("keynest.default.v1")));
  }

  @Test
  void versionOneRulesAreStoredInTheShapeOlderReleasesRead() throws Exception {
    String bearer = session();
    String id = JsonPath.read(
      mvc.perform(put(SETTINGS).header("Authorization", bearer).contentType(MediaType.APPLICATION_JSON).content("""
        {"mode":"custom","rules":{"minLength":12,"maxLength":64,"minCategories":1,"requireUpper":false,
        "requireLower":true,"requireDigit":false,"requireSymbol":false,"excludeAmbiguous":false,
        "forbidWhitespace":true,"forbidUsernameSubstring":false,"bannedSubstrings":[],"bannedRegexes":[]}}
        """)).andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.id");
    String stored = jdbc.queryForObject("select password_policy from users where password_policy like ?", String.class,
      "%" + id + "%");
    org.junit.jupiter.api.Assertions.assertFalse(stored.contains("characterSets"), stored);
    org.junit.jupiter.api.Assertions.assertFalse(stored.contains("maxConsecutive"), stored);
    org.junit.jupiter.api.Assertions.assertTrue(stored.contains("\"minLength\":12"), stored);
  }

  @Test
  void lengthBlocklistPresetKeepsTheOwnersBlockedStrings() throws Exception {
    String bearer = session();
    mvc.perform(get(SETTINGS).header("Authorization", bearer)).andExpect(jsonPath("$.mode", is("default")));
    String body = mvc
      .perform(put(SETTINGS).header("Authorization", bearer).contentType(MediaType.APPLICATION_JSON)
        .content("{\"mode\":\"length-blocklist\",\"bannedSubstrings\":[\"keynest\",\"keynest\"]}"))
      .andExpect(status().isOk()).andExpect(jsonPath("$.mode", is("length-blocklist")))
      .andExpect(jsonPath("$.rules.minLength", is(15))).andExpect(jsonPath("$.rules.maxConsecutive", is(4)))
      .andExpect(jsonPath("$.rules.forbidWhitespace", is(false))).andExpect(jsonPath("$.rules.minCategories", is(0)))
      .andExpect(jsonPath("$.rules.bannedSubstrings[0]", is("keynest")))
      .andExpect(jsonPath("$.rules.bannedSubstrings.length()", is(1))).andReturn().getResponse().getContentAsString();
    String id = JsonPath.read(body, "$.id");
    org.junit.jupiter.api.Assertions.assertTrue(id.startsWith("keynest.length-blocklist.v1."), id);
    mvc.perform(post("/api/v1/tools/validate").header("Authorization", bearer).contentType(MediaType.APPLICATION_JSON)
      .content("{\"password\":\"correct horse battery\"}")).andExpect(jsonPath("$.valid", is(true)));
    mvc.perform(post("/api/v1/tools/validate").header("Authorization", bearer).contentType(MediaType.APPLICATION_JSON)
      .content("{\"password\":\"my keynest passphrase\"}")).andExpect(jsonPath("$.valid", is(false)));
    mvc.perform(post("/api/v1/tools/validate").header("Authorization", bearer).contentType(MediaType.APPLICATION_JSON)
      .content("{\"password\":\"correct horse aaaaa\"}")).andExpect(jsonPath("$.valid", is(false)));
    mvc.perform(post("/api/v1/tools/generate").header("Authorization", bearer)).andExpect(status().isOk())
      .andExpect(jsonPath("$.valid", is(true))).andExpect(jsonPath("$.policyId", is(id)));
    // Switching again without a list keeps the current blocked strings.
    mvc.perform(put(SETTINGS).header("Authorization", bearer).contentType(MediaType.APPLICATION_JSON)
      .content("{\"mode\":\"length-blocklist\"}")).andExpect(jsonPath("$.rules.bannedSubstrings[0]", is("keynest")));
    // The preset takes no custom rules, and the list keeps the account limits.
    mvc.perform(put(SETTINGS).header("Authorization", bearer).contentType(MediaType.APPLICATION_JSON)
      .content("{\"mode\":\"length-blocklist\",\"rules\":{\"minLength\":8}}")).andExpect(status().isBadRequest());
    mvc.perform(put(SETTINGS).header("Authorization", bearer).contentType(MediaType.APPLICATION_JSON)
      .content("{\"mode\":\"length-blocklist\",\"bannedSubstrings\":[\"\"]}")).andExpect(status().isBadRequest());
  }

  @Test
  void customRulesTakeCharacterSetsAndARunLimit() throws Exception {
    String bearer = session();
    String rules = """
      {"mode":"custom","rules":{
        "minLength":10,"maxLength":20,"minCategories":0,
        "requireUpper":false,"requireLower":false,"requireDigit":false,"requireSymbol":false,
        "excludeAmbiguous":false,"forbidWhitespace":true,"forbidUsernameSubstring":false,
        "bannedSubstrings":[],"bannedRegexes":[],
        "characterSets":{"allowed":["lower","digit",{"custom":"-_"}],"required":[["digit"],[{"custom":"-_"}]]},
        "maxConsecutive":2
      }}
      """;
    mvc.perform(put(SETTINGS).header("Authorization", bearer).contentType(MediaType.APPLICATION_JSON).content(rules))
      .andExpect(status().isOk()).andExpect(jsonPath("$.mode", is("custom")))
      .andExpect(jsonPath("$.rules.maxConsecutive", is(2)))
      .andExpect(jsonPath("$.rules.characterSets.allowed[0]", is("lower")))
      .andExpect(jsonPath("$.rules.characterSets.allowed[2].custom", is("-_")))
      .andExpect(jsonPath("$.rules.characterSets.required[1][0].custom", is("-_")));
    mvc.perform(get("/api/v1/tools/policy").header("Authorization", bearer))
      .andExpect(jsonPath("$.rules.characterSets.allowed[1]", is("digit")));
    mvc.perform(post("/api/v1/tools/validate").header("Authorization", bearer).contentType(MediaType.APPLICATION_JSON)
      .content("{\"password\":\"abc12-defg\"}")).andExpect(jsonPath("$.valid", is(true)));
    mvc.perform(post("/api/v1/tools/validate").header("Authorization", bearer).contentType(MediaType.APPLICATION_JSON)
      .content("{\"password\":\"ABC12-defg\"}")).andExpect(jsonPath("$.valid", is(false)));
    for (int i = 0; i < 5; i++) {
      String generated = JsonPath.read(mvc.perform(post("/api/v1/tools/generate").header("Authorization", bearer))
        .andExpect(jsonPath("$.valid", is(true))).andReturn().getResponse().getContentAsString(), "$.password");
      org.junit.jupiter.api.Assertions.assertTrue(generated.matches("[a-z0-9_-]{10,20}"), generated);
    }
    // Rules no password can meet, unknown classes and too many groups are refused, and nothing changes.
    for (String broken : new String[]{"\"allowed\":[\"lower\"],\"required\":[[\"digit\"]]", "\"allowed\":[\"emoji\"]",
      "\"allowed\":[{\"custom\":\"é\"}]",
      "\"allowed\":[\"lower\"],\"required\":[" + "[\"lower\"],".repeat(8) + "[\"lower\"]]", "\"required\":[]",
      "\"allowed\":[42]"}) {
      mvc.perform(put(SETTINGS).header("Authorization", bearer).contentType(MediaType.APPLICATION_JSON)
        .content(rules.replace(SETS, broken))).andExpect(status().isBadRequest());
      org.junit.jupiter.api.Assertions.assertTrue(rules.contains(SETS));
      mvc.perform(get(SETTINGS).header("Authorization", bearer)).andExpect(jsonPath("$.rules.maxConsecutive", is(2)));
    }
    mvc.perform(put(SETTINGS).header("Authorization", bearer).contentType(MediaType.APPLICATION_JSON)
      .content(rules.replace("\"maxConsecutive\":2", "\"maxConsecutive\":17"))).andExpect(status().isBadRequest());
    mvc.perform(get(SETTINGS).header("Authorization", bearer)).andExpect(jsonPath("$.rules.maxConsecutive", is(2)));
  }

  @Test
  void convertGoesBetweenPolicyFilesSiteRulesAndTheAccountAndStoresNothing() throws Exception {
    String bearer = session();
    String convert = SETTINGS + "/convert";
    // The account's own rules, in both other forms.
    String own = mvc
      .perform(post(convert).header("Authorization", bearer).contentType(MediaType.APPLICATION_JSON).content("{}"))
      .andExpect(status().isOk()).andExpect(jsonPath("$.rules.minLength", is(16)))
      .andExpect(jsonPath("$.accountProblems.length()", is(0))).andReturn().getResponse().getContentAsString();
    String siteRules = JsonPath.read(own, "$.siteRules");
    org.junit.jupiter.api.Assertions.assertTrue(siteRules.contains("minlength: 16; maxlength: 128;"), siteRules);
    String policyFile = JsonPath.read(own, "$.policyFile");
    org.junit.jupiter.api.Assertions.assertTrue(policyFile.contains("\"version\" : 1"), policyFile);
    org.junit.jupiter.api.Assertions.assertTrue(policyFile.contains("\"id\" : \"keynest.exported\""), policyFile);
    // A policy file loads back to the same rules.
    mvc
      .perform(post(convert).header("Authorization", bearer).contentType(MediaType.APPLICATION_JSON).content(
        new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode().put("policyFile", policyFile).toString()))
      .andExpect(status().isOk()).andExpect(jsonPath("$.rules.minLength", is(16)))
      .andExpect(jsonPath("$.rules.maxAgeDays", is(90)));
    // Site rules build on the account's rules and say what gave way.
    mvc
      .perform(post(convert).header("Authorization", bearer).contentType(MediaType.APPLICATION_JSON)
        .content("{\"siteRules\":\"minlength: 6; maxlength: 6; allowed: digit; max-consecutive: 2;\"}"))
      .andExpect(status().isOk()).andExpect(jsonPath("$.rules.minLength", is(6)))
      .andExpect(jsonPath("$.rules.maxLength", is(6))).andExpect(jsonPath("$.rules.maxConsecutive", is(2)))
      .andExpect(jsonPath("$.rules.characterSets.allowed[0]", is("digit")))
      .andExpect(jsonPath("$.notKept", org.hamcrest.Matchers.hasItem("minLength")))
      .andExpect(jsonPath("$.notKept", org.hamcrest.Matchers.hasItem("requireUpper")))
      .andExpect(jsonPath("$.accountProblems", org.hamcrest.Matchers.hasItems("minLength", "maxLength")));
    // Bad input is refused with a reason; both at once is refused.
    mvc.perform(post(convert).header("Authorization", bearer).contentType(MediaType.APPLICATION_JSON)
      .content("{\"siteRules\":\"minlength 6\"}")).andExpect(status().isBadRequest());
    mvc.perform(post(convert).header("Authorization", bearer).contentType(MediaType.APPLICATION_JSON)
      .content("{\"policyFile\":\"{}\"}")).andExpect(status().isBadRequest());
    mvc.perform(post(convert).header("Authorization", bearer).contentType(MediaType.APPLICATION_JSON)
      .content("{\"policyFile\":\"{}\",\"siteRules\":\"minlength: 8;\"}")).andExpect(status().isBadRequest());
    mvc.perform(post(convert).header("Authorization", bearer).contentType(MediaType.APPLICATION_JSON)
      .content("{\"policyFile\":\"" + "x".repeat(16_385) + "\"}")).andExpect(status().isBadRequest());
    mvc.perform(post(convert).header("Authorization", bearer).contentType(MediaType.APPLICATION_JSON)
      .content("{\"policyFile\":\"" + "x".repeat(70_000) + "\"}")).andExpect(status().isPayloadTooLarge());
    mvc.perform(post(convert).header("Authorization", bearer).contentType(MediaType.APPLICATION_JSON)
      .content("{\"other\":\"x\"}")).andExpect(status().isBadRequest());
    mvc.perform(post(convert).contentType(MediaType.APPLICATION_JSON).content("{}"))
      .andExpect(status().isUnauthorized());
    mvc.perform(get(SETTINGS).header("Authorization", bearer)).andExpect(jsonPath("$.mode", is("default")))
      .andExpect(jsonPath("$.id", is("keynest.default.v1")));
  }

  private String session() throws Exception {
    return "Bearer "
      + mvc.getDispatcherServlet().getWebApplicationContext().getBean(dev.keynest.manager.testing.TestAccounts.class)
        .register(UUID.randomUUID() + "@example.com", "SyntheticMaster!42").token();
  }
}
