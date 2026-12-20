package dev.keynest.manager.policy;

import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.startsWith;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import dev.keynest.manager.http.ApiPaths;
import dev.keynest.manager.testing.TestAccounts;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

/** ADR-0030 §3, §4 and §7: site rules for Vault items, the account switch and change-password links. */
@SpringBootTest
@AutoConfigureMockMvc
class SiteRulesIntegrationTest {
  private static final String SETTINGS = ApiPaths.ACCOUNT_PASSWORD_POLICY;
  /** 12 characters: devstore.cn allows at most 12, so its rules cut the Keynest default (16) down to 12. */
  private static final String SHORT = "Kq7#Zt9!mW2$";
  @Autowired
  MockMvc mvc;
  @Autowired
  SiteRulesCatalog catalog;
  @Autowired
  TestAccounts accounts;

  @Test
  void aListedSitesRulesApplyToItsItemsAndTheServerChoosesThem() throws Exception {
    String owner = session();
    String siteId = "keynest.site.devstore.cn." + catalog.dataset();
    lookup(owner, "https://mail.devstore.cn/login").andExpect(status().isOk())
      .andExpect(header().string("Cache-Control", "no-store")).andExpect(jsonPath("$.host", is("mail.devstore.cn")))
      .andExpect(jsonPath("$.site.domain", is("devstore.cn")))
      .andExpect(jsonPath("$.site.rules", is("minlength: 6; maxlength: 12;")))
      .andExpect(jsonPath("$.site.dataset", is(catalog.dataset()))).andExpect(jsonPath("$.status", is("APPLIED")))
      .andExpect(jsonPath("$.policy.id", is(siteId))).andExpect(jsonPath("$.policy.rules.maxLength", is(12)))
      .andExpect(jsonPath("$.accountPolicy.id", is("keynest.default.v1")))
      .andExpect(jsonPath("$.accountPolicy.rules.minLength", is(16)))
      .andExpect(jsonPath("$.notKept", hasItem("minLength")))
      .andExpect(jsonPath("$.changePasswordUrl", is("https://mail.devstore.cn/.well-known/change-password")));

    // Generation and the check on save use the site's rules, and the item records them.
    String generated = item(owner,
      "{\"label\":\"Mail\",\"url\":\"https://mail.devstore.cn\",\"generate\":true," + "\"policyId\":\"" + siteId
        + "\"}")
      .andExpect(status().isOk()).andExpect(jsonPath("$.policyId", is(siteId))).andReturn().getResponse()
      .getContentAsString();
    String password = JsonPath
      .read(mvc.perform(post(ApiPaths.vaultItemReveal(JsonPath.read(generated, "$.id"))).header("Authorization", owner))
        .andReturn().getResponse().getContentAsString(), "$.password");
    org.assertj.core.api.Assertions.assertThat(password).hasSize(12);
    String saved = JsonPath
      .read(item(owner, "{\"label\":\"Short\",\"url\":\"https://devstore.cn\",\"password\":\"" + SHORT + "\"}")
        .andExpect(status().isOk()).andExpect(jsonPath("$.policyId", is(siteId))).andReturn().getResponse()
        .getContentAsString(), "$.id");

    // A client cannot pick the account's rules, or any other, for a listed site; nor site rules for another site.
    item(owner, "{\"label\":\"Stale form\",\"url\":\"https://devstore.cn\",\"password\":\"" + SHORT
      + "\",\"policyId\":\"keynest.default.v1\"}").andExpect(status().isConflict());
    item(owner, "{\"label\":\"Elsewhere\",\"url\":\"https://unlisted-example.org\",\"password\":\"" + SHORT
      + "\",\"policyId\":\"" + siteId + "\"}").andExpect(status().isConflict());
    item(owner, "{\"label\":\"Elsewhere\",\"url\":\"https://unlisted-example.org\",\"password\":\"" + SHORT + "\"}")
      .andExpect(status().isBadRequest());
    item(owner, "{\"label\":\"Plain http\",\"url\":\"http://devstore.cn\",\"password\":\"" + SHORT + "\"}")
      .andExpect(status().isBadRequest());

    // Moving the item to an unlisted site and changing the password uses the account rules again.
    mvc
      .perform(put(ApiPaths.vaultItem(saved)).header("Authorization", owner).contentType(MediaType.APPLICATION_JSON)
        .content("{\"url\":\"https://unlisted-example.org\",\"password\":\"" + SHORT + "\"}"))
      .andExpect(status().isBadRequest());
    mvc
      .perform(put(ApiPaths.vaultItem(saved)).header("Authorization", owner).contentType(MediaType.APPLICATION_JSON)
        .content("{\"password\":\"" + "Hn4@Vb8%xP3&" + "\",\"policyId\":\"" + siteId + "\"}"))
      .andExpect(status().isOk()).andExpect(jsonPath("$.policyId", is(siteId)));

    // The health report checks the item against its site's rules while they apply.
    health(owner).andExpect(jsonPath("$.policyId", is("keynest.default.v1")))
      .andExpect(jsonPath("$.failsCurrentRules.length()", is(0))).andExpect(jsonPath("$.expired.length()", is(0)));
  }

  @Test
  void theSwitchTurnsSiteRulesOffAndOnWithoutTouchingTheRules() throws Exception {
    String owner = session();
    String siteId = "keynest.site.devstore.cn." + catalog.dataset();
    String id = JsonPath
      .read(item(owner, "{\"label\":\"Short\",\"url\":\"https://devstore.cn\",\"password\":\"" + SHORT + "\"}")
        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.id");
    mvc.perform(get(SETTINGS).header("Authorization", owner)).andExpect(jsonPath("$.siteRules", is(true)));

    mvc
      .perform(put(SETTINGS).header("Authorization", owner).contentType(MediaType.APPLICATION_JSON)
        .content("{\"siteRules\":false}"))
      .andExpect(status().isOk()).andExpect(jsonPath("$.siteRules", is(false)))
      .andExpect(jsonPath("$.mode", is("default"))).andExpect(jsonPath("$.id", is("keynest.default.v1")));
    lookup(owner, "https://devstore.cn").andExpect(jsonPath("$.status", is("SWITCHED_OFF")))
      .andExpect(jsonPath("$.site.domain", is("devstore.cn")))
      .andExpect(jsonPath("$.policy.id", is("keynest.default.v1")));
    item(owner, "{\"label\":\"Short\",\"url\":\"https://devstore.cn\",\"password\":\"" + SHORT + "\"}")
      .andExpect(status().isBadRequest());
    item(owner, "{\"label\":\"Old form\",\"url\":\"https://devstore.cn\",\"password\":\"" + SHORT + "\",\"policyId\":\""
      + siteId + "\"}").andExpect(status().isConflict());

    // With site rules off the report checks the item against the account rules, and says which rules it used.
    health(owner).andExpect(jsonPath("$.failsCurrentRules[0].id", is(id)))
      .andExpect(jsonPath("$.failsCurrentRules[0].savedUnderPolicyId", is(siteId)))
      .andExpect(jsonPath("$.failsCurrentRules[0].checkedAgainstPolicyId", is("keynest.default.v1"))).andExpect(
        jsonPath("$.failsCurrentRules[0].changePasswordUrl", is("https://devstore.cn/.well-known/change-password")));

    // Changing the rules keeps the switch; the switch alone keeps the rules; an empty request is refused.
    mvc
      .perform(put(SETTINGS).header("Authorization", owner).contentType(MediaType.APPLICATION_JSON)
        .content("{\"mode\":\"length-blocklist\"}"))
      .andExpect(status().isOk()).andExpect(jsonPath("$.siteRules", is(false)))
      .andExpect(jsonPath("$.mode", is("length-blocklist")));
    mvc
      .perform(put(SETTINGS).header("Authorization", owner).contentType(MediaType.APPLICATION_JSON)
        .content("{\"siteRules\":true}"))
      .andExpect(status().isOk()).andExpect(jsonPath("$.siteRules", is(true)))
      .andExpect(jsonPath("$.mode", is("length-blocklist")));
    mvc.perform(put(SETTINGS).header("Authorization", owner).contentType(MediaType.APPLICATION_JSON).content("{}"))
      .andExpect(status().isBadRequest());
    mvc.perform(put(SETTINGS).header("Authorization", owner).contentType(MediaType.APPLICATION_JSON)
      .content("{\"siteRules\":false,\"bannedSubstrings\":[\"x\"]}")).andExpect(status().isBadRequest());
    mvc.perform(get(SETTINGS).header("Authorization", owner)).andExpect(jsonPath("$.siteRules", is(true)));
    // The switch belongs to the account: another owner keeps the default.
    mvc.perform(get(SETTINGS).header("Authorization", session())).andExpect(jsonPath("$.siteRules", is(true)));
  }

  @Test
  void lookupGivesLinksOnlyForHttpsHostsAndRefusesOddBodies() throws Exception {
    String owner = session();
    lookup(owner, "https://www.23andme.com/login").andExpect(jsonPath("$.status", is("NOT_LISTED")))
      .andExpect(jsonPath("$.site", nullValue()))
      .andExpect(jsonPath("$.changePasswordUrl", is("https://you.23andme.com/user/edit/password/")))
      .andExpect(jsonPath("$.policy.id", is("keynest.default.v1")));
    for (String url : new String[]{"http://devstore.cn", "https://192.168.0.1/", "https://intranet/", "not a url"}) {
      lookup(owner, url).andExpect(status().isOk()).andExpect(jsonPath("$.host", nullValue()))
        .andExpect(jsonPath("$.status", is("NOT_LISTED"))).andExpect(jsonPath("$.changePasswordUrl", nullValue()));
    }
    mvc.perform(post(ApiPaths.VAULT_SITE_RULES).header("Authorization", owner).contentType(MediaType.APPLICATION_JSON)
      .content("{}")).andExpect(status().isOk()).andExpect(jsonPath("$.policy.id", startsWith("keynest.")));
    mvc.perform(post(ApiPaths.VAULT_SITE_RULES).header("Authorization", owner).contentType(MediaType.APPLICATION_JSON)
      .content("{\"url\":\"https://devstore.cn\",\"rules\":\"minlength: 1;\"}")).andExpect(status().isBadRequest());
    mvc.perform(post(ApiPaths.VAULT_SITE_RULES).header("Authorization", owner).contentType(MediaType.APPLICATION_JSON)
      .content("{\"url\":\"https://" + "a".repeat(17_000) + ".com\"}")).andExpect(status().isPayloadTooLarge());
    mvc.perform(post(ApiPaths.VAULT_SITE_RULES).contentType(MediaType.APPLICATION_JSON)
      .content("{\"url\":\"https://devstore.cn\"}")).andExpect(status().isUnauthorized());
  }

  private ResultActions lookup(String owner, String url) throws Exception {
    return mvc
      .perform(post(ApiPaths.VAULT_SITE_RULES).header("Authorization", owner).contentType(MediaType.APPLICATION_JSON)
        .content(new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode().put("url", url).toString()));
  }

  private ResultActions item(String owner, String body) throws Exception {
    return mvc.perform(
      post(ApiPaths.VAULT_ITEMS).header("Authorization", owner).contentType(MediaType.APPLICATION_JSON).content(body));
  }

  private ResultActions health(String owner) throws Exception {
    return mvc.perform(post(ApiPaths.VAULT_HEALTH).header("Authorization", owner)).andExpect(status().isOk());
  }

  private String session() {
    return "Bearer " + accounts.register(UUID.randomUUID() + "@example.com", "SyntheticMaster!42").token();
  }
}
