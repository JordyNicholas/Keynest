package dev.keynest.manager.vault;

import com.jayway.jsonpath.JsonPath;
import dev.keynest.manager.http.ApiPaths;
import dev.keynest.manager.security.SecurityEventLogger;
import dev.keynest.manager.testing.TestAccounts;
import java.util.List;
import java.util.Map;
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.is;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * ADR-0028 over HTTP with the rollback anchor on, run on H2 and on PostgreSQL: findings against the rules in force now,
 * reuse within one owner only, the expiry buckets, items that differ from the anchor listed as unchecked without their
 * details, a busy answer, no password in the answer or the log, and no item, label or count in the security event.
 */
@SpringBootTest(properties = {"keynest.vault.anchor.enabled=true", "keynest.rate-limit.enabled=false"})
@AutoConfigureMockMvc
@ExtendWith(OutputCaptureExtension.class)
abstract class VaultHealthHttpContract {
  private static final String MASTER = "MasterPassphrase!42";
  private static final String WEAK = "aabbccdd";
  private static final String SETTINGS = "/api/v1/account/password-policy";
  private static final String LENIENT = """
    {"mode":"custom","rules":{
      "minLength":8,"maxLength":128,"minCategories":1,
      "requireUpper":false,"requireLower":false,"requireDigit":false,"requireSymbol":false,
      "excludeAmbiguous":false,"forbidWhitespace":false,"forbidUsernameSubstring":false,
      "bannedSubstrings":[],"bannedRegexes":[]
    }}
    """;

  @Autowired
  MockMvc mvc;
  @Autowired
  TestAccounts accounts;
  @Autowired
  JdbcTemplate jdbc;
  @Autowired
  VaultHealthAdmission admission;
  @Test
  void reportsRuleFailuresReuseAndExpiryForTheOwnerOnly(CapturedOutput output) throws Exception {
    var ownerAccount = accounts.register("health-owner-" + UUID.randomUUID() + "@example.invalid", MASTER);
    var otherAccount = accounts.register("health-other-" + UUID.randomUUID() + "@example.invalid", MASTER);
    String owner = ownerAccount.token();
    String other = otherAccount.token();
    // Generated under the default rules, so these pass them.
    String strong = create(owner, "Strong", "https://three.example", null, null);
    String expired = create(owner, "Expired", "https://four.example", null, -1);
    String soon = create(owner, "Soon", "https://five.example", null, 3);
    String lenient = policy(owner, LENIENT);
    policy(other, LENIENT);
    String first = create(owner, "First", "https://one.example", WEAK, null);
    String second = create(owner, "Second", "https://two.example", WEAK, null);
    String theirs = create(other, "Theirs", "https://one.example", WEAK, null);
    policy(owner, "{\"mode\":\"default\"}");

    String report = check(owner).andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
      .andExpect(jsonPath("$.checkedCount", is(5))).andExpect(jsonPath("$.attentionCount", is(4)))
      .andExpect(jsonPath("$.policyId", is("keynest.default.v1"))).andReturn().getResponse().getContentAsString();

    List<String> failing = JsonPath.read(report, "$.failsCurrentRules[*].id");
    assertThat(failing).containsExactlyInAnyOrder(first, second);
    List<String> savedUnder = JsonPath.read(report, "$.failsCurrentRules[*].savedUnderPolicyId");
    assertThat(savedUnder).containsOnly(lenient);
    List<List<String>> violations = JsonPath.read(report, "$.failsCurrentRules[*].violations");
    assertThat(violations).allSatisfy(codes -> assertThat(codes).isNotEmpty().allMatch(c -> c.startsWith("password.")));
    assertThat(JsonPath.<Integer>read(report, "$.reused.length()")).isEqualTo(1);
    List<String> reused = JsonPath.read(report, "$.reused[0].items[*].id");
    assertThat(reused).containsExactlyInAnyOrder(first, second);
    assertThat(JsonPath.<List<String>>read(report, "$.expired[*].id")).containsExactly(expired);
    assertThat(JsonPath.<List<String>>read(report, "$.expiresSoon[*].id")).containsExactly(soon);
    assertThat(JsonPath.<List<String>>read(report, "$.notChangedInOverAYear")).isEmpty();
    assertThat(JsonPath.<List<String>>read(report, "$.unchecked")).isEmpty();
    assertThat(report).doesNotContain(WEAK).doesNotContain(theirs).doesNotContain(MASTER).doesNotContain(strong);

    // The other owner's identical password is not reuse for them either: one item, no group.
    String theirReport = check(other).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
    assertThat(JsonPath.<List<Object>>read(theirReport, "$.reused")).isEmpty();
    assertThat(theirReport).doesNotContain(first).doesNotContain(second);

    // The event records the outcome only: no item, label or count. The background writer stores these two checks'
    // events shortly, so wait for those rather than for any other test's.
    String action = SecurityEventLogger.Action.VAULT_HEALTH_CHECK.name();
    String these = "select * from security_events where action = ? and account_id in (?, ?)";
    Object[] args = {action, ownerAccount.userId(), otherAccount.userId()};
    long deadline = System.nanoTime() + java.time.Duration.ofSeconds(10).toNanos();
    while (jdbc.queryForList(these, args).size() < 2 && System.nanoTime() < deadline)
      Thread.sleep(50);
    List<Map<String, Object>> events = jdbc.queryForList(these, args);
    assertThat(events).hasSize(2).allSatisfy(event -> {
      assertThat(event.get("item_id")).isNull();
      assertThat(event.get("counts")).isNull();
    });
    assertThat(events.toString()).doesNotContain(first).doesNotContain("First").doesNotContain(WEAK);

    // Nothing the check reads reaches the log.
    assertThat(output.getAll()).doesNotContain(WEAK).doesNotContain("\"First\"").doesNotContain(first);
  }

  @Test
  void itemsThatDifferFromTheAnchorAreUncheckedWithoutTheirDetails() throws Exception {
    String owner = register("health-anchor");
    String changed = create(owner, "Original", "https://one.example", null, null);
    String gone = create(owner, "Gone", "https://two.example", null, null);
    String kept = create(owner, "Kept", "https://three.example", null, null);
    jdbc.update("UPDATE vault_items SET label = ? WHERE id = ?", "Changed behind the API", UUID.fromString(changed));
    jdbc.update("DELETE FROM vault_items WHERE id = ?", UUID.fromString(gone));

    String report = check(owner).andExpect(status().isOk()).andExpect(jsonPath("$.checkedCount", is(1))).andReturn()
      .getResponse().getContentAsString();
    assertThat(JsonPath.<List<String>>read(report, "$.unchecked[*].id")).containsExactlyInAnyOrder(changed, gone);
    assertThat(JsonPath.<List<String>>read(report, "$.unchecked[*].reason")).containsOnly("VAULT_ITEM_UNAVAILABLE");
    assertThat(JsonPath.<List<Object>>read(report, "$.unchecked[*].label")).containsOnlyNulls();
    assertThat(report).doesNotContain("Changed behind the API").doesNotContain(kept);
  }

  @Test
  void aSecondCheckForTheSameOwnerOnThisInstanceIsBusy() throws Exception {
    var registered = accounts.register("health-busy-" + UUID.randomUUID() + "@example.invalid", MASTER);
    try (var running = admission.acquire(registered.userId())) {
      check(registered.token()).andExpect(status().isTooManyRequests()).andExpect(header().string("Retry-After", "5"))
        .andExpect(header().string("Cache-Control", "no-store")).andExpect(jsonPath("$.code", is("VAULT_HEALTH_BUSY")));
      // Another owner still has a slot.
      check(register("health-free")).andExpect(status().isOk());
    }
    check(registered.token()).andExpect(status().isOk());
  }

  private org.springframework.test.web.servlet.ResultActions check(String token) throws Exception {
    return mvc.perform(post(ApiPaths.VAULT_HEALTH).header("Authorization", "Bearer " + token));
  }

  private String policy(String token, String settings) throws Exception {
    return JsonPath
      .read(mvc.perform(put(SETTINGS).header("Authorization", "Bearer " + token).contentType(MediaType.APPLICATION_JSON)
        .content(settings)).andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.id");
  }

  private String create(String token, String label, String url, String password, Integer expiresInDays)
    throws Exception {
    String secret = password == null ? "\"generate\":true" : "\"password\":\"" + password + "\"";
    String expiry = expiresInDays == null ? "" : ",\"expiresInDays\":" + expiresInDays;
    return JsonPath.read(mvc
      .perform(post(ApiPaths.VAULT_ITEMS).header("Authorization", "Bearer " + token)
        .contentType(MediaType.APPLICATION_JSON).content(
          "{\"label\":\"%s\",\"url\":\"%s\",\"username\":\"someone\",%s%s}".formatted(label, url, secret, expiry)))
      .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.id");
  }

  private String register(String prefix) {
    return accounts.register(prefix + "-" + UUID.randomUUID() + "@example.invalid", MASTER).token();
  }
}
