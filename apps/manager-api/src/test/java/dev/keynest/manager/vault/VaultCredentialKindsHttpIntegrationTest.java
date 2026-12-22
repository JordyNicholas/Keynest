package dev.keynest.manager.vault;

import com.jayway.jsonpath.JsonPath;
import dev.keynest.manager.http.ApiPaths;
import dev.keynest.manager.testing.TestAccounts;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * ADR-0031 build step 2 over HTTP with the rollback anchor on: each kind is saved under its own rules, the kind is fixed,
 * an authenticator key or recovery codes link only to the owner's own login, a backup passphrase is never the account
 * password, recovery codes are marked used against the revealed generation, a row whose kind and policy ID disagree is
 * never opened, and the health report treats each kind by its own rules. No secret reaches an answer or the log.
 */
@SpringBootTest(properties = {"keynest.vault.anchor.enabled=true", "keynest.rate-limit.enabled=false"})
@AutoConfigureMockMvc
@ExtendWith(OutputCaptureExtension.class)
class VaultCredentialKindsHttpIntegrationTest {
  /**
   * ADR-0035 §5: the anchor's details digest covers the kind, so with the anchor on it refuses a row whose kind a
   * database writer changed before the policy ID check sees it. {@link VaultCredentialKindsWithoutAnchorHttpIntegrationTest}
   * runs the same tests with the anchor off, where the policy ID check refuses it.
   */
  String mismatchReason() {
    return "rollback_anchor";
  }

  String mismatchCode() {
    return "VAULT_ITEM_UNAVAILABLE";
  }

  String mismatchHealthReason() {
    return "VAULT_ITEM_UNAVAILABLE";
  }

  /**
   * What deleting such a row, or creating a login with its username and URL, answers: the anchor refuses every write
   * to a row that differs from it, and the duplicate check meets the row (ADR-0025).
   */
  int mismatchWriteStatus() {
    return 409;
  }

  private static final String MASTER = "MasterPassphrase!42 kinds";
  private static final String TOKEN = "ghp_SyntheticToken1234567890abcdEFGH";
  private static final String KEY = "JBSWY3DPEHPK3PXP";
  private static final String CODES = "aaaa-1111\nbbbb-2222\ncccc-3333";
  private static final String PASSPHRASE = "correct horse battery staple";

  @Autowired
  MockMvc mvc;
  @Autowired
  TestAccounts accounts;
  @Autowired
  JdbcTemplate jdbc;

  @Test
  void eachKindIsSavedUnderItsOwnRulesAndRevealedAsSaved(CapturedOutput output) throws Exception {
    String owner = register("kinds-save");
    String token = create(owner, "{\"label\":\"CI token\",\"kind\":\"api-token\",\"password\":\"%s\"}".formatted(TOKEN))
      .andExpect(status().isOk()).andExpect(jsonPath("$.kind", is("api-token")))
      .andExpect(jsonPath("$.policyId", is("keynest.kind.api-token.v1")))
      .andExpect(jsonPath("$.codesLeft", nullValue())).andReturn().getResponse().getContentAsString();
    String codes = create(owner,
      "{\"label\":\"Site codes\",\"kind\":\"recovery-codes\",\"password\":\"%s\"}"
        .formatted(CODES.replace("\n", "\\n")))
      .andExpect(status().isOk()).andExpect(jsonPath("$.codesLeft", is(3))).andReturn().getResponse()
      .getContentAsString();
    create(owner, "{\"label\":\"Site key\",\"kind\":\"authenticator-key\",\"password\":\"jbsw y3dp ehpk 3pxp\"}")
      .andExpect(status().isOk()).andExpect(jsonPath("$.policyId", is("keynest.kind.authenticator-key.v1")));
    String generated = create(owner, "{\"label\":\"Disk\",\"kind\":\"backup-passphrase\",\"generate\":true}")
      .andExpect(status().isOk()).andExpect(jsonPath("$.kind", is("backup-passphrase"))).andReturn().getResponse()
      .getContentAsString();

    assertThat(reveal(owner, id(token)).andExpect(status().isOk())
      .andExpect(header().string("Cache-Control", "no-store")).andReturn().getResponse().getContentAsString())
      .contains(TOKEN);
    assertThat(
      JsonPath.<String>read(reveal(owner, id(codes)).andReturn().getResponse().getContentAsString(), "$.password"))
      .isEqualTo(CODES);
    assertThat(
      JsonPath.<String>read(reveal(owner, id(generated)).andReturn().getResponse().getContentAsString(), "$.password"))
      .hasSize(24).matches("[A-Za-z0-9]+");

    mvc.perform(get(ApiPaths.VAULT_ITEMS).header("Authorization", "Bearer " + owner)).andExpect(status().isOk())
      .andExpect(jsonPath("$[*].kind", hasItem("authenticator-key")))
      .andExpect(jsonPath("$[*].unavailable", org.hamcrest.Matchers.everyItem(is(false))));
    assertThat(output.getAll()).doesNotContain(TOKEN).doesNotContain(KEY).doesNotContain("bbbb-2222");
  }

  @Test
  void kindRulesFormatsAndGenerationAreEnforcedWithoutEchoingTheSecret() throws Exception {
    String owner = register("kinds-rules");
    String refused = create(owner, "{\"label\":\"Bad\",\"kind\":\"api-token\",\"password\":\"token with spaces\"}")
      .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code", is("VAULT_PASSWORD_POLICY")))
      .andExpect(jsonPath("$.violations[0]", is("password.whitespace_forbidden"))).andReturn().getResponse()
      .getContentAsString();
    assertThat(refused).doesNotContain("token with spaces");
    create(owner, "{\"label\":\"Bad\",\"kind\":\"authenticator-key\",\"password\":\"JBSWY3DPEHPK3PX0\"}")
      .andExpect(status().isBadRequest()).andExpect(jsonPath("$.violations[0]", is("secret.not_base32")));
    create(owner, "{\"label\":\"Bad\",\"kind\":\"recovery-codes\",\"password\":\"abcd-efgh\\nABCD-EFGH\"}")
      .andExpect(status().isBadRequest()).andExpect(jsonPath("$.violations[0]", is("secret.duplicate_code")));
    create(owner, "{\"label\":\"Bad\",\"kind\":\"api-token\",\"generate\":true}").andExpect(status().isBadRequest());
    create(owner, "{\"label\":\"Bad\",\"kind\":\"secure-note\",\"password\":\"x\"}").andExpect(status().isBadRequest());
    // A client cannot name weaker rules than the kind's own.
    create(owner, "{\"label\":\"Bad\",\"kind\":\"api-token\",\"policyId\":\"keynest.default.v1\",\"password\":\"%s\"}"
      .formatted(TOKEN)).andExpect(status().isConflict());
    // The same secret on the same site may exist once per kind.
    String login = "{\"label\":\"Same\",\"url\":\"https://same.example\",\"username\":\"u\",\"password\":\"%s\"%s}";
    String shared = "Sx9!Kp7#Qm4$Wv8&Zt";
    create(owner, login.formatted(shared, "")).andExpect(status().isOk());
    create(owner, login.formatted(shared, ",\"kind\":\"api-token\"")).andExpect(status().isOk());
    create(owner, login.formatted(shared, ",\"kind\":\"api-token\"")).andExpect(status().isConflict())
      .andExpect(jsonPath("$.code", is("VAULT_ITEM_DUPLICATE")));
  }

  @Test
  void aBackupPassphraseIsNeverTheAccountPasswordAndHonoursBlockedStrings() throws Exception {
    String owner = register("kinds-passphrase");
    create(owner, "{\"label\":\"Disk\",\"kind\":\"backup-passphrase\",\"password\":\"%s\"}".formatted(MASTER))
      .andExpect(status().isBadRequest())
      .andExpect(jsonPath("$.violations[0]", is(VaultService.SAME_AS_ACCOUNT_PASSWORD)));
    String id = id(
      create(owner, "{\"label\":\"Disk\",\"kind\":\"backup-passphrase\",\"password\":\"%s\"}".formatted(PASSPHRASE))
        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
    update(owner, id, "{\"password\":\"%s\"}".formatted(MASTER)).andExpect(status().isBadRequest())
      .andExpect(jsonPath("$.violations[0]", is(VaultService.SAME_AS_ACCOUNT_PASSWORD)));
    mvc.perform(put("/api/v1/account/password-policy").header("Authorization", "Bearer " + owner)
      .contentType(MediaType.APPLICATION_JSON).content("""
        {"mode":"length-blocklist","bannedSubstrings":["horse"]}
        """)).andExpect(status().isOk());
    create(owner, "{\"label\":\"Disk 2\",\"kind\":\"backup-passphrase\",\"password\":\"another horse passphrase\"}")
      .andExpect(status().isBadRequest()).andExpect(jsonPath("$.violations[0]", is("password.banned_substring")));
  }

  @Test
  void theKindIsFixedAndTheForLinkNamesOnlyTheOwnersOwnLogin() throws Exception {
    String owner = register("kinds-link");
    String other = register("kinds-link-other");
    String login = id(create(owner, "{\"label\":\"Site\",\"url\":\"https://site.example\",\"generate\":true}")
      .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
    String theirs = id(
      create(other, "{\"label\":\"Theirs\",\"generate\":true}").andReturn().getResponse().getContentAsString());
    String token = id(create(owner, "{\"label\":\"Tok\",\"kind\":\"api-token\",\"password\":\"%s\"}".formatted(TOKEN))
      .andReturn().getResponse().getContentAsString());
    String key = id(create(owner,
      "{\"label\":\"Key\",\"kind\":\"authenticator-key\",\"password\":\"%s\",\"forItem\":\"%s\"}".formatted(KEY, login))
      .andExpect(status().isOk()).andExpect(jsonPath("$.forItem", is(login))).andReturn().getResponse()
      .getContentAsString());

    create(owner,
      "{\"label\":\"K2\",\"kind\":\"authenticator-key\",\"password\":\"%s\",\"forItem\":\"%s\"}".formatted(KEY, theirs))
      .andExpect(status().isNotFound());
    create(owner,
      "{\"label\":\"K3\",\"kind\":\"authenticator-key\",\"password\":\"%s\",\"forItem\":\"%s\"}".formatted(KEY, token))
      .andExpect(status().isBadRequest());
    create(owner,
      "{\"label\":\"T2\",\"kind\":\"api-token\",\"password\":\"%s9\",\"forItem\":\"%s\"}".formatted(TOKEN, login))
      .andExpect(status().isBadRequest());
    update(owner, token, "{\"kind\":\"login\"}").andExpect(status().isBadRequest());
    update(owner, key, "{\"kind\":\"authenticator-key\",\"label\":\"Key renamed\"}").andExpect(status().isOk())
      .andExpect(jsonPath("$.forItem", is(login)));
    update(owner, key, "{\"forItem\":\"\"}").andExpect(status().isOk()).andExpect(jsonPath("$.forItem", nullValue()));
    update(owner, key, "{\"forItem\":\"%s\"}".formatted(login)).andExpect(jsonPath("$.forItem", is(login)));

    // ADR-0036 §2: deleting the login moves it to Recently deleted; the link stays, flagged, and can't be made anew.
    mvc.perform(delete(ApiPaths.VAULT_ITEMS + "/" + login).header("Authorization", "Bearer " + owner))
      .andExpect(status().isOk());
    mvc.perform(get(ApiPaths.VAULT_ITEMS + "/" + key).header("Authorization", "Bearer " + owner))
      .andExpect(status().isOk()).andExpect(jsonPath("$.forItem", is(login)))
      .andExpect(jsonPath("$.forItemDeleted", is(true)));
    update(owner, key, "{\"label\":\"Key, again\",\"forItem\":\"%s\"}".formatted(login)).andExpect(status().isOk())
      .andExpect(jsonPath("$.forItem", is(login)));
    update(owner, key, "{\"forItem\":\"\"}").andExpect(status().isOk());
    update(owner, key, "{\"forItem\":\"%s\"}".formatted(login)).andExpect(status().isNotFound());
  }

  @Test
  void aRecoveryCodeIsMarkedUsedOnlyAgainstTheRevealedGeneration() throws Exception {
    String owner = register("kinds-codes");
    String id = id(create(owner,
      "{\"label\":\"Codes\",\"kind\":\"recovery-codes\",\"password\":\"%s\"}".formatted(CODES.replace("\n", "\\n")))
      .andReturn().getResponse().getContentAsString());
    long generation = ((Number) JsonPath.read(reveal(owner, id).andReturn().getResponse().getContentAsString(),
      "$.generation")).longValue();

    use(owner, id, 1, generation).andExpect(status().isOk()).andExpect(jsonPath("$.codesLeft", is(2)))
      .andExpect(header().string("Cache-Control", "no-store"));
    assertThat(JsonPath.<String>read(reveal(owner, id).andReturn().getResponse().getContentAsString(), "$.password"))
      .isEqualTo("aaaa-1111\ncccc-3333");
    // The same generation again is stale: a second tab cannot remove a different code.
    use(owner, id, 0, generation).andExpect(status().isConflict())
      .andExpect(jsonPath("$.code", is("VAULT_ITEM_CHANGED")));
    use(owner, id, 0, generation + 1).andExpect(status().isOk()).andExpect(jsonPath("$.codesLeft", is(1)));
    use(owner, id, 0, generation + 2).andExpect(status().isBadRequest());
    use(owner, id, 5, generation + 2).andExpect(status().isBadRequest());
    String token = id(create(owner, "{\"label\":\"Tok\",\"kind\":\"api-token\",\"password\":\"%s\"}".formatted(TOKEN))
      .andReturn().getResponse().getContentAsString());
    use(owner, token, 0, 1).andExpect(status().isBadRequest());
    use(register("kinds-codes-other"), id, 0, generation + 2).andExpect(status().isNotFound());
  }

  @Test
  void aRowWhoseKindAndPolicyDisagreeIsNeverOpened() throws Exception {
    String owner = register("kinds-mismatch");
    String token = id(create(owner, "{\"label\":\"Tok\",\"kind\":\"api-token\",\"password\":\"%s\"}".formatted(TOKEN))
      .andReturn().getResponse().getContentAsString());
    // Only a database writer can do this.
    jdbc.update("UPDATE vault_items SET kind = 'login' WHERE id = ?", UUID.fromString(token));

    String listed = mvc.perform(get(ApiPaths.VAULT_ITEMS).header("Authorization", "Bearer " + owner))
      .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
    assertThat(JsonPath.<List<String>>read(listed, "$[?(@.id == '" + token + "')].unavailableReason"))
      .containsExactly(mismatchReason());
    assertThat(listed).doesNotContain("\"Tok\"");
    reveal(owner, token).andExpect(status().isConflict()).andExpect(jsonPath("$.code", is(mismatchCode())));
    update(owner, token, "{\"label\":\"Renamed\"}").andExpect(status().isConflict());
    String report = mvc.perform(post(ApiPaths.VAULT_HEALTH).header("Authorization", "Bearer " + owner))
      .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
    assertThat(JsonPath.<List<String>>read(report, "$.unchecked[*].reason")).containsExactly(mismatchHealthReason());
    mvc.perform(delete(ApiPaths.VAULT_ITEMS + "/" + token).header("Authorization", "Bearer " + owner))
      .andExpect(status().is(mismatchWriteStatus()));
  }

  @Test
  void theHealthReportChecksEachKindByItsOwnRules() throws Exception {
    String owner = register("kinds-health");
    String token = id(create(owner, "{\"label\":\"Tok\",\"kind\":\"api-token\",\"password\":\"%s\"}".formatted(TOKEN))
      .andReturn().getResponse().getContentAsString());
    create(owner, "{\"label\":\"Tok 2\",\"url\":\"https://ci.example\",\"kind\":\"api-token\","
      + "\"password\":\"%s\",\"expiresInDays\":30}".formatted(TOKEN)).andExpect(status().isOk());
    id(create(owner, "{\"label\":\"Key 1\",\"kind\":\"authenticator-key\",\"password\":\"%s\"}".formatted(KEY))
      .andReturn().getResponse().getContentAsString());
    create(owner, "{\"label\":\"Key 2\",\"url\":\"https://two.example\",\"kind\":\"authenticator-key\","
      + "\"password\":\"%s\"}".formatted(KEY)).andExpect(status().isOk());
    String codes = id(
      create(owner, "{\"label\":\"Codes\",\"kind\":\"recovery-codes\",\"password\":\"x1x1-y2y2\\nz3z3-w4w4\"}")
        .andReturn().getResponse().getContentAsString());

    String report = mvc.perform(post(ApiPaths.VAULT_HEALTH).header("Authorization", "Bearer " + owner))
      .andExpect(status().isOk()).andExpect(jsonPath("$.checkedCount", is(5))).andReturn().getResponse()
      .getContentAsString();
    assertThat(JsonPath.<List<Object>>read(report, "$.failsCurrentRules")).isEmpty();
    // Tokens with the same secret are reuse; two authenticator keys with the same seed are not compared.
    assertThat(JsonPath.<Integer>read(report, "$.reused.length()")).isEqualTo(1);
    assertThat(JsonPath.<List<String>>read(report, "$.reused[0].items[*].label")).containsOnly("Tok", "Tok 2");
    assertThat(JsonPath.<List<String>>read(report, "$.fewRecoveryCodesLeft[*].id")).containsExactly(codes);
    assertThat(JsonPath.<List<String>>read(report, "$.tokensWithoutExpiry[*].id")).containsExactly(token);
    assertThat(JsonPath.<Integer>read(report, "$.attentionCount")).isEqualTo(3);
    assertThat(report).doesNotContain(TOKEN).doesNotContain(KEY).doesNotContain("x1x1-y2y2");
  }

  @Test
  void searchAndOverviewShowKindsFilterByKindAndHideAMismatchedRow() throws Exception {
    String owner = register("kinds-search");
    String login = id(create(owner, "{\"label\":\"Site\",\"url\":\"https://site.example\",\"generate\":true}")
      .andReturn().getResponse().getContentAsString());
    String codes = id(
      create(owner, ("{\"label\":\"Codes\",\"kind\":\"recovery-codes\",\"password\":\"%s\"," + "\"forItem\":\"%s\"}")
        .formatted(CODES.replace("\n", "\\n"), login)).andReturn().getResponse().getContentAsString());
    String token = id(create(owner,
      "{\"label\":\"Tok\",\"url\":\"https://ci.example\",\"username\":\"bot\","
        + "\"kind\":\"api-token\",\"password\":\"%s\"}".formatted(TOKEN))
      .andReturn().getResponse().getContentAsString());

    String page = search(owner, "{}").andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
    assertThat(JsonPath.<List<String>>read(page, "$.items[?(@.id == '" + codes + "')].kind"))
      .containsExactly("recovery-codes");
    assertThat(JsonPath.<List<Integer>>read(page, "$.items[?(@.id == '" + codes + "')].codesLeft")).containsExactly(3);
    assertThat(JsonPath.<List<String>>read(page, "$.items[?(@.id == '" + codes + "')].forItem")).containsExactly(login);
    String filtered = search(owner, "{\"kind\":\"api-token\"}").andExpect(status().isOk()).andReturn().getResponse()
      .getContentAsString();
    assertThat(JsonPath.<List<String>>read(filtered, "$.items[*].id")).containsExactly(token);
    search(owner, "{\"kind\":\"secure-note\"}").andExpect(status().isBadRequest());
    mvc.perform(get(ApiPaths.VAULT_OVERVIEW).header("Authorization", "Bearer " + owner)).andExpect(status().isOk())
      .andExpect(jsonPath("$.recent[*].kind", hasItem("api-token")));

    // A row whose kind and policy disagree shows no details in search either, and is no duplicate of a new login.
    jdbc.update("UPDATE vault_items SET kind = 'login' WHERE id = ?", UUID.fromString(token));
    String after = search(owner, "{}").andReturn().getResponse().getContentAsString();
    assertThat(JsonPath.<List<String>>read(after, "$.items[?(@.id == '" + token + "')].unavailableReason"))
      .containsExactly(mismatchReason());
    assertThat(after).doesNotContain("ci.example");
    create(owner,
      "{\"label\":\"Same place\",\"url\":\"https://ci.example\",\"username\":\"bot\"," + "\"generate\":true}")
      .andExpect(status().is(mismatchWriteStatus() == 409 ? 409 : 200));
  }

  private ResultActions search(String token, String body) throws Exception {
    return mvc.perform(post(ApiPaths.VAULT_SEARCH).header("Authorization", "Bearer " + token)
      .contentType(MediaType.APPLICATION_JSON).content(body));
  }

  private ResultActions create(String token, String body) throws Exception {
    return mvc.perform(post(ApiPaths.VAULT_ITEMS).header("Authorization", "Bearer " + token)
      .contentType(MediaType.APPLICATION_JSON).content(body));
  }

  private ResultActions update(String token, String id, String body) throws Exception {
    return mvc.perform(put(ApiPaths.VAULT_ITEMS + "/" + id).header("Authorization", "Bearer " + token)
      .contentType(MediaType.APPLICATION_JSON).content(body));
  }

  private ResultActions reveal(String token, String id) throws Exception {
    return mvc.perform(post(ApiPaths.VAULT_ITEMS + "/" + id + "/reveal").header("Authorization", "Bearer " + token));
  }

  private ResultActions use(String token, String id, int index, long generation) throws Exception {
    return mvc.perform(post(ApiPaths.VAULT_ITEMS + "/" + id + "/recovery-codes/use")
      .header("Authorization", "Bearer " + token).contentType(MediaType.APPLICATION_JSON)
      .content("{\"index\":%d,\"generation\":%d}".formatted(index, generation)));
  }

  private static String id(String body) {
    return JsonPath.read(body, "$.id");
  }

  private String register(String prefix) {
    return accounts.register(prefix + "-" + UUID.randomUUID() + "@example.invalid", MASTER).token();
  }
}
