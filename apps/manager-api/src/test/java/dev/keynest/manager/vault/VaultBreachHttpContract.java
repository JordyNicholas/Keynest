package dev.keynest.manager.vault;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.keynest.manager.http.ApiPaths;
import dev.keynest.manager.testing.TestAccounts;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * ADR-0045 §5 over HTTP, on H2 and on PostgreSQL, with every AI switch off: the items at a site, whether each password
 * was changed since, what shares one, and never a secret, another owner's item or a claim that nothing is affected.
 */
@SpringBootTest(properties = {"keynest.vault.anchor.enabled=true", "keynest.rate-limit.enabled=false"})
@AutoConfigureMockMvc
@ExtendWith(OutputCaptureExtension.class)
abstract class VaultBreachHttpContract {
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String SHARED = "Synth3tic-Shared-Key!4722";
  private static final LocalDate TODAY = LocalDate.now(ZoneOffset.UTC);

  @Autowired
  MockMvc mvc;
  @Autowired
  TestAccounts accounts;
  @Autowired
  JdbcTemplate jdbc;
  @Autowired
  VaultHealthAdmission admission;
  private UUID ownerId;
  private String token;

  @BeforeEach
  void owner() {
    var registered = accounts.register("breach-" + UUID.randomUUID() + "@example.invalid", "MasterPassphrase!42");
    ownerId = registered.userId();
    token = registered.token();
  }

  private String create(Map<String, Object> fields) throws Exception {
    var body = new HashMap<String, Object>(fields);
    if (!body.containsKey("password"))
      body.put("generate", true);
    return JSON.readTree(mvc
      .perform(post(ApiPaths.VAULT_ITEMS).header("Authorization", "Bearer " + token)
        .contentType(MediaType.APPLICATION_JSON).content(JSON.writeValueAsString(body)))
      .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).path("id").asText();
  }

  private ResultActions search(Map<String, ?> body) throws Exception {
    return mvc.perform(post(ApiPaths.VAULT_BREACH_CHECK).header("Authorization", "Bearer " + token)
      .contentType(MediaType.APPLICATION_JSON).content(JSON.writeValueAsString(body)));
  }

  private JsonNode report(Map<String, ?> body) throws Exception {
    return JSON.readTree(search(body).andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
      .andReturn().getResponse().getContentAsString());
  }

  private static JsonNode item(JsonNode report, String id) {
    for (JsonNode item : report.path("affected"))
      if (item.path("id").asText().equals(id))
        return item;
    throw new AssertionError("item not in the report");
  }

  @Test
  void findsTheLoginsAtTheSiteAndWhatSharesTheirPassword(CapturedOutput output) throws Exception {
    String atSite = create(
      Map.of("label", "Fern", "url", "https://login.fernhollow.example/a", "username", "marina", "password", SHARED));
    String byName = create(Map.of("label", "Old Fernhollow forum"));
    String sharing = create(Map.of("label", "Elsewhere", "url", "https://quillbrook.example", "password", SHARED));
    String other = create(Map.of("label", "Unrelated", "url", "https://notfernhollow.example"));
    String deleted = create(Map.of("label", "Deleted", "url", "https://fernhollow.example", "password", SHARED));
    mvc.perform(delete(ApiPaths.vaultItem(deleted)).header("Authorization", "Bearer " + token))
      .andExpect(status().is2xxSuccessful());

    JsonNode report = report(Map.of("sites", List.of("www.Fernhollow.example"), "companies", List.of("Fernhollow"),
      "lastDay", TODAY.toString()));

    assertThat(report.path("searched").path("sites")).extracting(JsonNode::asText)
      .containsExactly("fernhollow.example");
    assertThat(report.path("searched").path("lastDay").asText()).isEqualTo(TODAY.toString());
    assertThat(report.path("affected")).extracting(item -> item.path("id").asText()).containsExactly(atSite, byName);
    JsonNode first = item(report, atSite);
    assertThat(first.path("match").asText()).isEqualTo("SITE");
    assertThat(first.path("status").asText()).isEqualTo("CHANGE");
    assertThat(first.path("username").asText()).isEqualTo("marina");
    assertThat(first.path("changePasswordUrl").asText())
      .isEqualTo("https://login.fernhollow.example/.well-known/change-password");
    assertThat(first.path("sharedWith")).extracting(item -> item.path("id").asText()).containsExactly(sharing);
    assertThat(item(report, byName).path("match").asText()).isEqualTo("NAME");
    assertThat(item(report, byName).path("sharedWith")).isEmpty();
    assertThat(report.toString()).doesNotContain(SHARED).doesNotContain(other).doesNotContain(deleted);
    assertThat(report.path("uncheckedCount").asInt()).isZero();
    assertThat(output.getAll()).doesNotContain(SHARED).doesNotContain("fernhollow").doesNotContain("Fernhollow");

    // Another owner gets nothing of it.
    owner();
    JsonNode theirs = report(Map.of("sites", List.of("fernhollow.example")));
    assertThat(theirs.path("affected")).isEmpty();
  }

  /** Through the API, without touching the database: a password rotated today after a breach in the past. */
  @Test
  void rotatingAPasswordCountsAsChangingIt() throws Exception {
    String id = create(Map.of("label", "Fern", "url", "https://fernhollow.example"));
    Map<String, Object> search = Map.of("sites", List.of("fernhollow.example"), "lastDay",
      TODAY.minusDays(3).toString());
    assertThat(item(report(search), id).path("status").asText()).isEqualTo("ADDED_SINCE");
    mvc
      .perform(put(ApiPaths.vaultItem(id)).header("Authorization", "Bearer " + token)
        .contentType(MediaType.APPLICATION_JSON).content("{\"password\":\"" + SHARED + "\"}"))
      .andExpect(status().isOk());
    JsonNode changed = item(report(search), id);
    assertThat(changed.path("status").asText()).isEqualTo("CHANGED_SINCE");
    assertThat(changed.has("lastChangedAt")).isTrue();
  }

  @Test
  void whatBelongsToAnAffectedLoginIsListedWithIt() throws Exception {
    String login = create(Map.of("label", "Fern", "url", "https://fernhollow.example"));
    String codes = create(Map.of("label", "Codes", "kind", "recovery-codes", "forItem", login, "password",
      "AAAA-1111\nBBBB-2222\nCCCC-3333"));
    JsonNode report = report(Map.of("companies", List.of("Fernhollow Inc."), "lastDay", TODAY.toString()));
    assertThat(item(report, codes).path("kind").asText()).isEqualTo("recovery-codes");
    assertThat(item(report, codes).has("changePasswordUrl")).isFalse();
    assertThat(item(report, login).path("kind").asText()).isEqualTo("login");
  }

  /** An item Keynest can't read is counted, so an empty answer never hides one. */
  @Test
  void itemsThatDifferFromTheAnchorAreCountedAndNotShown() throws Exception {
    String changed = create(Map.of("label", "Fern", "url", "https://fernhollow.example"));
    String gone = create(Map.of("label", "Gone", "url", "https://fernhollow.example", "username", "g"));
    jdbc.update("UPDATE vault_items SET label = ? WHERE id = ?", "Changed behind the API", UUID.fromString(changed));
    jdbc.update("DELETE FROM vault_items WHERE id = ?", UUID.fromString(gone));
    JsonNode report = report(Map.of("sites", List.of("fernhollow.example")));
    assertThat(report.path("affected")).isEmpty();
    assertThat(report.path("uncheckedCount").asInt()).isEqualTo(2);
  }

  @ParameterizedTest
  @ValueSource(strings = {"{}", "{\"sites\":[],\"companies\":[]}", "{\"sites\":[\"acme\"]}",
    "{\"sites\":[\"10.0.0.1\"]}", "{\"companies\":[\"...\"]}", "{\"companies\":[\" \"]}", "{\"companies\":[null]}",
    "{\"sites\":[\"a.example\",\"b.example\",\"c.example\",\"d.example\",\"e.example\",\"f.example\"]}",
    "{\"companies\":[\"Acme\"],\"lastDay\":\"1899-01-01\"}", "{\"companies\":[\"Acme\"],\"lastDay\":\"2999-01-01\"}",
    "{\"companies\":[\"Acme\"],\"lastDay\":\"soon\"}", "{\"companies\":[\"Acme\"],\"lastDay\":20260101}",
    "{\"companies\":\"Acme\"}", "{\"companies\":[7]}", "{\"companies\":[\"Acme\"],\"more\":1}",
    "{\"sites\":[\"co.uk\"]}", "{\"companies\":[\"Acme\"]} x", "[]", "null", "", "{"})
  void aSearchItCantAnswerIsRefused(String body) throws Exception {
    mvc
      .perform(post(ApiPaths.VAULT_BREACH_CHECK).header("Authorization", "Bearer " + token)
        .contentType(MediaType.APPLICATION_JSON).content(body))
      .andExpect(status().isBadRequest()).andExpect(header().string("Cache-Control", "no-store"))
      .andExpect(jsonPath("$.code").value("VAULT_BREACH_CHECK_INVALID"));
  }

  @Test
  void itSharesTheHealthReportsLimit() throws Exception {
    try (var running = admission.acquire(ownerId)) {
      search(Map.of("companies", List.of("Acme"))).andExpect(status().isTooManyRequests())
        .andExpect(header().string("Retry-After", "5")).andExpect(jsonPath("$.code").value("VAULT_HEALTH_BUSY"));
    }
    search(Map.of("companies", List.of("Acme"))).andExpect(status().isOk());
  }
}
