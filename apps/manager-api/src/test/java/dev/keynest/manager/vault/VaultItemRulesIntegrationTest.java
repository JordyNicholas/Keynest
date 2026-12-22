package dev.keynest.manager.vault;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jayway.jsonpath.JsonPath;
import dev.keynest.manager.http.ApiPaths;
import dev.keynest.manager.policy.ItemRulesText;
import dev.keynest.manager.testing.TestAccounts;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

/**
 * ADR-0032 §4, §5 and §7: an owner's own rules for one Vault item apply only where the site list does not, only with
 * site rules on and only to a website password; the policy ID names the string's digest, so a string edited in the
 * database is not used.
 */
@SpringBootTest(properties = "keynest.rate-limit.enabled=false")
@AutoConfigureMockMvc
class VaultItemRulesIntegrationTest {
  /** Whether items are written with sealed metadata (ADR-0035); the plain-again mode runs these tests too. */
  boolean sealed() {
    return true;
  }

  /** What a page might declare: at most 12 characters, so the Keynest default (16) cannot be met. */
  private static final String RULES = "minlength: 8; maxlength: 12; required: lower; required: digit; allowed: ascii-printable;";
  private static final String PAGE_ID = ItemRulesText.policyId(RULES);
  private static final String UNLISTED = "https://unlisted-example.org/signup";
  /** 12 characters, every type, so it meets the default's types and the page's length. */
  private static final String SHORT = "Kq7#Zt9!mW2$";
  private static final String LONG = "Kq7#Zt9!mW2$Hn4@Vb8%";
  private static final ObjectMapper JSON = new ObjectMapper();

  @Autowired
  MockMvc mvc;
  @Autowired
  TestAccounts accounts;
  @Autowired
  JdbcTemplate jdbc;

  @Test
  void anOwnersOwnRulesApplyToOneUnlistedItemAndStayWithIt() throws Exception {
    String owner = session();
    assertThat(PAGE_ID).matches("keynest\\.page\\.[0-9a-f]{32}");
    lookup(owner, UNLISTED, RULES).andExpect(status().isOk()).andExpect(jsonPath("$.status", is("ITEM_RULES")))
      .andExpect(jsonPath("$.policy.id", is(PAGE_ID))).andExpect(jsonPath("$.policy.rules.maxLength", is(12)))
      .andExpect(jsonPath("$.accountPolicy.id", is("keynest.default.v1")))
      .andExpect(jsonPath("$.changePasswordUrl", is("https://unlisted-example.org/.well-known/change-password")));
    // Without the rules the same URL resolves to the account rules, which refuse the short password.
    item(owner, body("Shop", UNLISTED).put("password", SHORT)).andExpect(status().isBadRequest())
      .andExpect(jsonPath("$.code", is("VAULT_PASSWORD_POLICY")));

    String id = JsonPath.read(item(owner, body("Shop", UNLISTED).put("password", SHORT).put("itemRules", "  " + RULES))
      .andExpect(status().isOk()).andExpect(jsonPath("$.policyId", is(PAGE_ID)))
      .andExpect(jsonPath("$.itemRules", is(RULES))).andExpect(jsonPath("$.itemRulesUnavailable", nullValue()))
      .andReturn().getResponse().getContentAsString(), "$.id");
    // ADR-0035: sealed with the item's other details, so the plain column stays empty.
    assertThat(
      jdbc.queryForObject("SELECT item_rules FROM vault_items WHERE id = ?", String.class, UUID.fromString(id)))
      .isEqualTo(sealed() ? null : RULES);

    // Generation follows them, and a client cannot name other rules for them.
    String generated = JsonPath.read(
      item(owner, body("Generated", UNLISTED).put("generate", true).put("itemRules", RULES).put("policyId", PAGE_ID))
        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(),
      "$.id");
    String password = JsonPath
      .read(mvc.perform(post(ApiPaths.vaultItemReveal(generated)).header("Authorization", owner))
        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.password");
    assertThat(password).hasSize(12);
    item(owner,
      body("Stale", UNLISTED).put("password", SHORT).put("itemRules", RULES).put("policyId", "keynest.default.v1"))
      .andExpect(status().isConflict());

    // A new password keeps them when the request names none; a URL-only edit keeps them; rules change only with a
    // new password.
    update(owner, id, JSON.createObjectNode().put("password", "Hn4@Vb8%xP3&").put("policyId", PAGE_ID))
      .andExpect(status().isOk()).andExpect(jsonPath("$.policyId", is(PAGE_ID)));
    update(owner, id, JSON.createObjectNode().put("url", "https://unlisted-example.org/account"))
      .andExpect(status().isOk()).andExpect(jsonPath("$.itemRules", is(RULES)));
    // Sending the item's own rules back unchanged, for example with a label edit, changes nothing.
    update(owner, id, JSON.createObjectNode().put("label", "Shop account").put("itemRules", RULES))
      .andExpect(status().isOk()).andExpect(jsonPath("$.itemRules", is(RULES)));
    update(owner, id, JSON.createObjectNode().put("itemRules", "")).andExpect(status().isBadRequest())
      .andExpect(jsonPath("$.code", is("VAULT_ITEM_RULES")))
      .andExpect(jsonPath("$.violations[0]", is("item_rules.needs_new_password")));
    health(owner).andExpect(jsonPath("$.failsCurrentRules.length()", is(0)));

    // Removing them puts the item back on the account rules.
    update(owner, id, JSON.createObjectNode().put("password", SHORT).put("itemRules", ""))
      .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code", is("VAULT_PASSWORD_POLICY")));
    update(owner, id, JSON.createObjectNode().put("password", LONG).put("itemRules", "")).andExpect(status().isOk())
      .andExpect(jsonPath("$.policyId", is("keynest.default.v1"))).andExpect(jsonPath("$.itemRules", nullValue()));
    assertThat(
      jdbc.queryForObject("SELECT item_rules FROM vault_items WHERE id = ?", String.class, UUID.fromString(id)))
      .isNull();
  }

  @Test
  void theSiteListTheSwitchTheKindAndTheStringItselfCanRefuseThem() throws Exception {
    String owner = session();
    // A listed site keeps the reviewed list's rules.
    lookup(owner, "https://devstore.cn", RULES).andExpect(jsonPath("$.status", is("LISTED_SITE_WINS")))
      .andExpect(jsonPath("$.site.domain", is("devstore.cn")));
    refused(item(owner, body("Listed", "https://devstore.cn").put("password", SHORT).put("itemRules", RULES)),
      "item_rules.listed_site");
    // An address that is not https, and a kind other than a website password.
    lookup(owner, "http://unlisted-example.org", RULES).andExpect(jsonPath("$.status", is("NO_HTTPS_ADDRESS")));
    refused(item(owner, body("Plain", "http://unlisted-example.org").put("password", SHORT).put("itemRules", RULES)),
      "item_rules.needs_https");
    refused(item(owner, body("Token", null).put("kind", "api-token").put("password", "ghp_SyntheticToken1234567890ab")
      .put("itemRules", RULES)), "item_rules.not_login");
    // The string itself: malformed, not printable ASCII, too long, or impossible together with the account rules.
    refused(item(owner, body("Bad", UNLISTED).put("password", SHORT).put("itemRules", "minlength 8")),
      "rules.expected_colon");
    refused(item(owner, body("Bad", UNLISTED).put("password", SHORT).put("itemRules", "minlength: 8;\u00e9")),
      "item_rules.not_ascii");
    refused(item(owner, body("Bad", UNLISTED).put("password", SHORT).put("itemRules", "x".repeat(2_049))),
      "rules.too_long");
    String impossible = "maxlength: 3; required: upper; required: lower; required: digit; required: special;";
    lookup(owner, UNLISTED, impossible).andExpect(jsonPath("$.status", is("CANNOT_APPLY")))
      .andExpect(jsonPath("$.policy.id", is("keynest.default.v1")));
    refused(item(owner, body("Bad", UNLISTED).put("password", SHORT).put("itemRules", impossible)),
      "item_rules.cannot_apply");
    // Keynest does not generate under 8 characters, though the owner may save such a password by hand.
    String six = "maxlength: 6; allowed: ascii-printable;";
    refused(item(owner, body("Short", UNLISTED).put("generate", true).put("itemRules", six)),
      "item_rules.too_short_to_generate");
    item(owner, body("Short", UNLISTED).put("password", "Kq7#Zt").put("itemRules", six)).andExpect(status().isOk());
    // Replacing rules goes through the same checks: not for a listed site.
    String listed = JsonPath.read(item(owner, body("Shop", UNLISTED).put("password", SHORT).put("itemRules", RULES))
      .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.id");
    refused(
      update(owner, listed,
        JSON.createObjectNode().put("url", "https://devstore.cn").put("password", SHORT).put("itemRules", RULES)),
      "item_rules.listed_site");
    lookup(owner, UNLISTED, "minlength 8").andExpect(status().isBadRequest())
      .andExpect(jsonPath("$.violations[0]", is("rules.expected_colon")));
    // With site rules off, an owner's own rules are off too.
    mvc.perform(put(ApiPaths.ACCOUNT_PASSWORD_POLICY).header("Authorization", owner)
      .contentType(MediaType.APPLICATION_JSON).content("{\"siteRules\":false}")).andExpect(status().isOk());
    lookup(owner, UNLISTED, RULES).andExpect(jsonPath("$.status", is("SWITCHED_OFF")))
      .andExpect(jsonPath("$.policy.id", is("keynest.default.v1")));
    refused(item(owner, body("Off", UNLISTED).put("password", SHORT).put("itemRules", RULES)),
      "item_rules.switched_off");
    // Saved rules stay stored, but with the switch off the report and the next password use the account rules.
    health(owner).andExpect(jsonPath("$.failsCurrentRules[0].checkedAgainstPolicyId", is("keynest.default.v1")));
    update(owner, listed, JSON.createObjectNode().put("password", "Hn4@Vb8%xP3&")).andExpect(status().isBadRequest())
      .andExpect(jsonPath("$.code", is("VAULT_PASSWORD_POLICY")));
    update(owner, listed, JSON.createObjectNode().put("password", LONG)).andExpect(status().isOk())
      .andExpect(jsonPath("$.policyId", is("keynest.default.v1"))).andExpect(jsonPath("$.itemRules", nullValue()));
  }

  @Test
  void theDatabaseRefusesRulesOnAnyKindButAWebsitePassword() throws Exception {
    String owner = session();
    String token = JsonPath.read(
      item(owner, body("Token", null).put("kind", "api-token").put("password", "ghp_SyntheticToken1234567890abcdEFGH"))
        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(),
      "$.id");
    org.assertj.core.api.Assertions
      .assertThatThrownBy(
        () -> jdbc.update("UPDATE vault_items SET item_rules = ? WHERE id = ?", RULES, UUID.fromString(token)))
      .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
  }

  @Test
  void aStringEditedInTheDatabaseIsNotUsedButThePasswordStillOpens() throws Exception {
    String owner = session();
    String id = JsonPath.read(item(owner, body("Shop", UNLISTED).put("password", SHORT).put("itemRules", RULES))
      .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.id");
    jdbc.update("UPDATE vault_items SET item_rules = ? WHERE id = ?", "minlength: 1; maxlength: 12;",
      UUID.fromString(id));
    if (sealed()) {
      // ADR-0035: a sealed row keeps no detail in the clear, so one written there makes the whole item unreadable.
      // The rollback anchor's details digest covers the plain column too (§5), so it refuses the item first.
      mvc.perform(get(ApiPaths.vaultItem(id)).header("Authorization", owner)).andExpect(status().isConflict())
        .andExpect(jsonPath("$.code", is("VAULT_ITEM_UNAVAILABLE")));
      mvc.perform(post(ApiPaths.vaultItemReveal(id)).header("Authorization", owner)).andExpect(status().isConflict())
        .andExpect(jsonPath("$.code", is("VAULT_ITEM_UNAVAILABLE")));
      return;
    }

    mvc.perform(get(ApiPaths.vaultItem(id)).header("Authorization", owner)).andExpect(status().isOk())
      .andExpect(jsonPath("$.policyId", is(PAGE_ID))).andExpect(jsonPath("$.itemRules", nullValue()))
      .andExpect(jsonPath("$.itemRulesUnavailable", is(true)));
    mvc.perform(post(ApiPaths.vaultItemReveal(id)).header("Authorization", owner)).andExpect(status().isOk())
      .andExpect(jsonPath("$.password", is(SHORT)));
    // The report checks it against the account rules instead, and says which rules it used.
    health(owner).andExpect(jsonPath("$.failsCurrentRules[0].id", is(id)))
      .andExpect(jsonPath("$.failsCurrentRules[0].savedUnderPolicyId", is(PAGE_ID)))
      .andExpect(jsonPath("$.failsCurrentRules[0].checkedAgainstPolicyId", is("keynest.default.v1")));
    // A new password without new rules falls back to what the URL finds.
    update(owner, id, JSON.createObjectNode().put("password", SHORT)).andExpect(status().isBadRequest());
    update(owner, id, JSON.createObjectNode().put("password", LONG)).andExpect(status().isOk())
      .andExpect(jsonPath("$.policyId", is("keynest.default.v1")))
      .andExpect(jsonPath("$.itemRulesUnavailable", nullValue()));
  }

  private static ObjectNode body(String label, String url) {
    ObjectNode body = JSON.createObjectNode().put("label", label);
    if (url != null)
      body.put("url", url);
    return body;
  }

  private static void refused(ResultActions result, String code) throws Exception {
    result.andExpect(status().isBadRequest()).andExpect(jsonPath("$.code", is("VAULT_ITEM_RULES")))
      .andExpect(jsonPath("$.violations[0]", is(code)));
  }

  private ResultActions lookup(String owner, String url, String itemRules) throws Exception {
    return mvc
      .perform(post(ApiPaths.VAULT_SITE_RULES).header("Authorization", owner).contentType(MediaType.APPLICATION_JSON)
        .content(JSON.createObjectNode().put("url", url).put("itemRules", itemRules).toString()));
  }

  private ResultActions item(String owner, ObjectNode body) throws Exception {
    return mvc.perform(post(ApiPaths.VAULT_ITEMS).header("Authorization", owner).contentType(MediaType.APPLICATION_JSON)
      .content(body.toString()));
  }

  private ResultActions update(String owner, String id, ObjectNode body) throws Exception {
    return mvc.perform(put(ApiPaths.vaultItem(id)).header("Authorization", owner)
      .contentType(MediaType.APPLICATION_JSON).content(body.toString()));
  }

  private ResultActions health(String owner) throws Exception {
    return mvc.perform(post(ApiPaths.VAULT_HEALTH).header("Authorization", owner)).andExpect(status().isOk());
  }

  private String session() {
    return "Bearer " + accounts.register(UUID.randomUUID() + "@example.com", "SyntheticMaster!42").token();
  }
}
