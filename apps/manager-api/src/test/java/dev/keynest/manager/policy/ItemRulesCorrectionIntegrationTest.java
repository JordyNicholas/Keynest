package dev.keynest.manager.policy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jayway.jsonpath.JsonPath;
import dev.keynest.manager.http.ApiPaths;
import dev.keynest.manager.testing.TestAccounts;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

/** ADR-0046 §3: an item's own rules corrected from what a website said, without AI. */
@SpringBootTest(properties = "keynest.rate-limit.enabled=false")
@AutoConfigureMockMvc
class ItemRulesCorrectionIntegrationTest {
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String CORRECT = ApiPaths.VAULT_ITEM_RULES_CORRECT;
  @Autowired
  MockMvc mvc;
  @Autowired
  TestAccounts accounts;

  @Test
  void addsALengthToAnItemWithoutRulesAndTheResultCanBeSaved() throws Exception {
    String owner = session();
    String answer = correct(owner, null, Map.of("maxLength", 18)).andExpect(status().isOk())
      .andExpect(header().string("Cache-Control", "no-store"))
      .andExpect(jsonPath("$.rules", is("allowed: ascii-printable; maxlength: 18;")))
      .andExpect(jsonPath("$.changed", is(true))).andExpect(jsonPath("$.gaveWay.length()", is(0)))
      .andExpect(jsonPath("$.before.minLength", is(16))).andExpect(jsonPath("$.before.maxLength", is(128)))
      .andExpect(jsonPath("$.after.minLength", is(16))).andExpect(jsonPath("$.after.maxLength", is(18)))
      .andExpect(jsonPath("$.item.minLength").doesNotExist()).andExpect(jsonPath("$.item.maxLength", is(18)))
      .andReturn().getResponse().getContentAsString();
    // Nothing else changes for the item: the same characters are allowed and required before and after.
    assertThat((Object) JsonPath.read(answer, "$.before.characterSets"))
      .isEqualTo(JsonPath.read(answer, "$.after.characterSets"));
    // The corrected rules are ordinary item rules: the site rules lookup takes them.
    mvc
      .perform(post(ApiPaths.VAULT_SITE_RULES).header("Authorization", owner).contentType(MediaType.APPLICATION_JSON)
        .content(JSON.writeValueAsString(
          Map.of("url", "https://unlisted-example.org", "itemRules", JsonPath.<String>read(answer, "$.rules")))))
      .andExpect(status().isOk()).andExpect(jsonPath("$.status", is("ITEM_RULES")))
      .andExpect(jsonPath("$.policy.rules.maxLength", is(18)));
  }

  @Test
  void correctionsBuildUpAndTheErrorWinsWhereBothCantBeTrue() throws Exception {
    String owner = session();
    String first = JsonPath.read(correct(owner, "required: lower; allowed: ascii-printable; maxlength: 20;",
      Map.of("symbolsAllowed", "ANY_EXCEPT_LISTED", "symbolsList", "#% ", "digit", "REQUIRED")).andReturn()
      .getResponse().getContentAsString(), "$.rules");
    assertThat(first).startsWith("required: digit; required: lower; allowed: upper, lower, digit, [")
      .endsWith("maxlength: 20;").doesNotContain("#").doesNotContain("%");
    correct(owner, first, Map.of("minLength", 24)).andExpect(status().isOk())
      .andExpect(jsonPath("$.gaveWay", is(java.util.List.of("LENGTH")))).andExpect(jsonPath("$.item.minLength", is(24)))
      .andExpect(jsonPath("$.item.maxLength").doesNotExist());
  }

  @Test
  void saysWhenACorrectionChangesNothingForTheItem() throws Exception {
    String owner = session();
    // The default account rules already ask for all four kinds and 16 characters.
    correct(owner, null, Map.of("uppercase", "REQUIRED", "minLength", 8)).andExpect(status().isOk())
      .andExpect(jsonPath("$.changed", is(false)));
    correct(owner, null, Map.of("symbol", "REQUIRED", "requiredSymbolsList", "!#"))
      .andExpect(jsonPath("$.changed", is(true)));
  }

  @Test
  void saysWhatIsWeakerThanTheAccountRules() throws Exception {
    correct(session(), null, Map.of("maxLength", 12, "symbol", "NOT_ALLOWED")).andExpect(status().isOk())
      .andExpect(jsonPath("$.notKept", hasItem("minLength"))).andExpect(jsonPath("$.notKept", hasItem("requireSymbol")))
      .andExpect(jsonPath("$.after.minLength", is(12)));
  }

  @Test
  void anAccountsOwnCharacterSetsStayAndOnlyTheOwnersAccountCounts() throws Exception {
    String owner = session();
    String other = session();
    mvc.perform(
      put(ApiPaths.ACCOUNT_PASSWORD_POLICY).header("Authorization", owner).contentType(MediaType.APPLICATION_JSON)
        .content("{\"mode\":\"custom\",\"rules\":{\"minLength\":14,\"maxLength\":64,\"requireUpper\":false,"
          + "\"requireLower\":false,\"requireDigit\":false,\"requireSymbol\":false,\"minCategories\":0,"
          + "\"excludeAmbiguous\":false,\"forbidWhitespace\":false,\"forbidUsernameSubstring\":true,"
          + "\"bannedSubstrings\":[],\"bannedRegexes\":[],\"characterSets\":{\"allowed\":[\"lower\",\"digit\","
          + "{\"custom\":\"-_\"}],\"required\":[[\"digit\"]]}}}"))
      .andExpect(status().isOk());
    correct(owner, null, Map.of("maxLength", 18)).andExpect(status().isOk())
      .andExpect(jsonPath("$.rules", is("required: digit; allowed: lower, digit, [-_]; maxlength: 18;")))
      .andExpect(jsonPath("$.before.minLength", is(14)));
    correct(other, null, Map.of("maxLength", 18))
      .andExpect(jsonPath("$.rules", is("allowed: ascii-printable; maxlength: 18;")));
  }

  /** Rules that only come back in another order change nothing for the item. */
  @Test
  void theOrderOfRequiredKindsIsNoChange() throws Exception {
    String owner = session();
    withoutTypeRules(owner, "");
    correct(owner, "required: lower; required: digit; allowed: ascii-printable;", Map.of("digit", "REQUIRED"))
      .andExpect(status().isOk()).andExpect(jsonPath("$.changed", is(false)));
    // The Password Rules class for symbols holds the space, so asking for a symbol does change that one.
    correct(owner, "required: special; allowed: ascii-printable;", Map.of("symbol", "REQUIRED"))
      .andExpect(status().isOk()).andExpect(jsonPath("$.changed", is(true)));
  }

  @Test
  void correctsNothingWhileWebsitesOwnRulesAreOff() throws Exception {
    String owner = session();
    withoutTypeRules(owner, ",\"siteRules\":false");
    refused(correct(owner, null, Map.of("maxLength", 18)), "item_rules.switched_off");
  }

  private void withoutTypeRules(String owner, String more) throws Exception {
    mvc
      .perform(put(ApiPaths.ACCOUNT_PASSWORD_POLICY).header("Authorization", owner)
        .contentType(MediaType.APPLICATION_JSON).content("{\"mode\":\"length-blocklist\"" + more + "}"))
      .andExpect(status().isOk());
  }

  @Test
  void refusesWhatCantBeUsedWithAFixedCode() throws Exception {
    String owner = session();
    refused(correct(owner, null, Map.of()), "item_rules.nothing_stated");
    refused(correct(owner, null, Map.of("spaces", "ALLOWED")), "item_rules.nothing_stated");
    refused(correct(owner, null, Map.of("minLength", 20, "maxLength", 10)), "item_rules.contradicts");
    refused(correct(owner, null, Map.of("minLength", 0)), "item_rules.contradicts");
    refused(
      correct(owner, null,
        Map.of("uppercase", "REQUIRED", "lowercase", "REQUIRED", "digit", "REQUIRED", "maxLength", 2)),
      "item_rules.cannot_apply");
    refused(correct(owner, "minlength: 8;" + " ".repeat(2100) + "maxlength: 20;", Map.of("maxLength", 12)),
      "rules.too_long");
    refused(correct(owner, "minlength 8", Map.of("maxLength", 12)), "rules.expected_colon");
    refused(correct(owner, "minlength: 8; \u00e9", Map.of("maxLength", 12)), "item_rules.not_ascii");
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "[]", "{}", "{\"stated\":null}", "{\"stated\":{\"length\":8}}",
    "{\"stated\":{\"maxLength\":\"8\"}}", "{\"stated\":{\"maxLength\":8.5}}",
    "{\"stated\":{\"maxLength\":99999999999}}", "{\"stated\":{\"uppercase\":\"required\"}}",
    "{\"stated\":{\"letterRequired\":1}}", "{\"stated\":{\"maxLength\":8},\"url\":\"https://example.org\"}",
    "{\"stated\":{\"maxLength\":8}} {}", "{\"stated\":{\"maxLength\":8,\"maxLength\":9}}",
    "{\"itemRules\":7,\"stated\":{\"maxLength\":8}}"})
  void refusesABodyOfAnotherShape(String body) throws Exception {
    mvc.perform(post(CORRECT).header("Authorization", session()).contentType(MediaType.APPLICATION_JSON).content(body))
      .andExpect(status().isBadRequest());
  }

  @Test
  void boundsTheBodyAndNeedsAnOwner() throws Exception {
    String owner = session();
    correct(owner, null, Map.of("symbolsAllowed", "ONLY_LISTED", "symbolsList", "!".repeat(201)))
      .andExpect(status().isBadRequest());
    correct(owner, "a".repeat(4097), Map.of("maxLength", 8)).andExpect(status().isBadRequest());
    correct(owner, "a".repeat(16_500), Map.of("maxLength", 8)).andExpect(status().isPayloadTooLarge());
    mvc.perform(post(CORRECT).header("Authorization", owner).contentType(MediaType.TEXT_PLAIN).content("x"))
      .andExpect(status().is4xxClientError());
    mvc.perform(post(CORRECT).contentType(MediaType.APPLICATION_JSON).content("{\"stated\":{\"maxLength\":8}}"))
      .andExpect(status().isUnauthorized());
  }

  @Test
  void nothingButPunctuationFromAListReachesTheRules() throws Exception {
    correct(session(), null, Map.of("symbolsAllowed", "ONLY_LISTED", "symbolsList", "a!\u00e9 #z"))
      .andExpect(status().isOk()).andExpect(jsonPath("$.rules", is("allowed: upper, lower, digit, [!#];")))
      .andExpect(jsonPath("$.gaveWay", not(hasItem("ALL"))))
      .andExpect(jsonPath("$.item.characterSets.allowed.length()", is(4)))
      .andExpect(jsonPath("$.item.characterSets.allowed[0:3]", containsInAnyOrder("upper", "lower", "digit")));
  }

  private static void refused(ResultActions answer, String code) throws Exception {
    answer.andExpect(status().isBadRequest()).andExpect(header().string("Cache-Control", "no-store"))
      .andExpect(jsonPath("$.code", is("VAULT_ITEM_RULES"))).andExpect(jsonPath("$.violations[0]", is(code)));
  }

  private ResultActions correct(String owner, String itemRules, Map<String, Object> stated) throws Exception {
    Map<String, Object> body = new LinkedHashMap<>();
    if (itemRules != null)
      body.put("itemRules", itemRules);
    body.put("stated", stated);
    return mvc.perform(post(CORRECT).header("Authorization", owner).contentType(MediaType.APPLICATION_JSON)
      .content(JSON.writeValueAsString(body)));
  }

  private String session() {
    return "Bearer " + accounts.register(UUID.randomUUID() + "@example.com", "SyntheticMaster!42").token();
  }
}
