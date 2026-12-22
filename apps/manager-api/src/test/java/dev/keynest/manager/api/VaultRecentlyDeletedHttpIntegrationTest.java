package dev.keynest.manager.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jayway.jsonpath.JsonPath;
import dev.keynest.manager.auth.UserAccountRepository;
import dev.keynest.manager.config.VaultKeyProperties;
import dev.keynest.manager.http.ApiPaths;
import dev.keynest.manager.testing.TestAccounts;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * ADR-0036: a delete moves an item to Recently deleted, where it is absent from the Vault, can be recovered without a
 * password and deleted for good only with the account password; the purge job deletes it after the retention period.
 */
@SpringBootTest(properties = "keynest.rate-limit.enabled=false")
@AutoConfigureMockMvc
class VaultRecentlyDeletedHttpIntegrationTest {
  private static final String PASSWORD = "Synthetic recently deleted passphrase!42";
  private static final ObjectMapper JSON = new ObjectMapper();
  @Autowired
  MockMvc mvc;
  @Autowired
  TestAccounts accounts;
  @Autowired
  JdbcTemplate jdbc;
  @Autowired
  dev.keynest.manager.vault.VaultRecentlyDeletedPurgeAccess purges;

  @Test
  void aDeletedItemLeavesTheVaultAndIsListedInRecentlyDeleted() throws Exception {
    String owner = register("recently-deleted");
    String kept = create(owner, "Kept", "https://kept.example");
    String gone = create(owner, "Gone", "https://gone.example");
    Instant before = Instant.now();

    mvc.perform(delete(ApiPaths.VAULT_ITEMS + "/" + gone).header("Authorization", "Bearer " + owner))
      .andExpect(status().isOk());

    // Absent from the Vault: the list, a read, a reveal, an update, search, the overview counts and the health report.
    assertThat(ids(owner)).containsExactly(kept);
    item(owner, gone).andExpect(status().isNotFound());
    mvc.perform(post(ApiPaths.VAULT_ITEMS + "/" + gone + "/reveal").header("Authorization", "Bearer " + owner))
      .andExpect(status().isNotFound());
    mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
      .put(ApiPaths.VAULT_ITEMS + "/" + gone).header("Authorization", "Bearer " + owner)
      .contentType(MediaType.APPLICATION_JSON).content("{\"label\":\"Back\"}")).andExpect(status().isNotFound());
    mvc.perform(delete(ApiPaths.VAULT_ITEMS + "/" + gone).header("Authorization", "Bearer " + owner))
      .andExpect(status().isNotFound());
    String search = mvc
      .perform(post(ApiPaths.VAULT_SEARCH).header("Authorization", "Bearer " + owner)
        .contentType(MediaType.APPLICATION_JSON).content("{\"query\":\"\"}"))
      .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
    assertThat(JsonPath.<List<String>>read(search, "$.items[*].id")).containsExactly(kept);
    assertThat(JsonPath.<Integer>read(search, "$.counts.total")).isEqualTo(1);
    assertThat(JsonPath.<Integer>read(search, "$.missingItems")).isZero();
    String health = mvc.perform(post(ApiPaths.VAULT_HEALTH).header("Authorization", "Bearer " + owner))
      .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
    assertThat(health).doesNotContain(gone);

    // Listed in Recently deleted with its label and the date the purge job deletes it.
    String listed = recentlyDeleted(owner);
    assertThat(JsonPath.<List<String>>read(listed, "$.items[*].id")).containsExactly(gone);
    assertThat(JsonPath.<String>read(listed, "$.items[0].label")).isEqualTo("Gone");
    assertThat(JsonPath.<Integer>read(listed, "$.retentionDays")).isEqualTo(30);
    Instant deletedAt = Instant.parse(JsonPath.read(listed, "$.items[0].deletedAt"));
    Instant purgeAt = Instant.parse(JsonPath.read(listed, "$.items[0].purgeAt"));
    assertThat(deletedAt).isAfterOrEqualTo(before.minusSeconds(1));
    assertThat(Duration.between(deletedAt, purgeAt)).isEqualTo(Duration.ofDays(30));
    // Another owner sees nothing of it and cannot recover it.
    String other = register("recently-deleted-other");
    assertThat(JsonPath.<List<String>>read(recentlyDeleted(other), "$.items")).isEmpty();
    recover(other, gone).andExpect(status().isNotFound());
  }

  @Test
  void recoveringBringsTheItemBackWithItsPasswordUnlessAnEqualItemWasAddedSince() throws Exception {
    String owner = register("recover");
    String item = create(owner, "Recovered", "https://recover.example");
    String password = reveal(owner, item);
    mvc.perform(delete(ApiPaths.VAULT_ITEMS + "/" + item).header("Authorization", "Bearer " + owner))
      .andExpect(status().isOk());

    recover(owner, item).andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
      .andExpect(jsonPath("$.id").value(item)).andExpect(jsonPath("$.label").value("Recovered"));
    assertThat(ids(owner)).containsExactly(item);
    assertThat(reveal(owner, item)).isEqualTo(password);
    assertThat(JsonPath.<List<String>>read(recentlyDeleted(owner), "$.items")).isEmpty();
    // An item in the Vault cannot be recovered.
    recover(owner, item).andExpect(status().isNotFound());

    // Deleted again, then added again with the same details: recovering would make a duplicate.
    mvc.perform(delete(ApiPaths.VAULT_ITEMS + "/" + item).header("Authorization", "Bearer " + owner))
      .andExpect(status().isOk());
    mvc.perform(post(ApiPaths.VAULT_ITEMS).header("Authorization", "Bearer " + owner)
      .contentType(MediaType.APPLICATION_JSON).content(JSON.createObjectNode().put("label", "Again")
        .put("url", "https://recover.example").put("password", password).toString()))
      .andExpect(status().isOk());
    recover(owner, item).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("VAULT_ITEM_DUPLICATE"));
    assertThat(JsonPath.<List<String>>read(recentlyDeleted(owner), "$.items[*].id")).containsExactly(item);
  }

  @Test
  void deletingForGoodNeedsTheAccountPasswordAndOnlyTakesItemsInRecentlyDeleted() throws Exception {
    String owner = register("delete-permanently");
    String inVault = create(owner, "In the Vault", null);
    String first = create(owner, "First", null), second = create(owner, "Second", null);
    batchDelete(owner, List.of(first, second)).andExpect(status().isOk())
      .andExpect(jsonPath("$.deletedCount").value(2));
    assertThat(ids(owner)).containsExactly(inVault);
    assertThat(JsonPath.<List<String>>read(recentlyDeleted(owner), "$.items[*].id")).containsExactlyInAnyOrder(first,
      second);
    // An item already in Recently deleted cannot be batch deleted again.
    batchDelete(owner, List.of(first)).andExpect(status().isNotFound())
      .andExpect(jsonPath("$.code").value("DELETE_SELECTION_UNAVAILABLE"));

    // A hijacked session without the password makes nothing unrecoverable.
    permanently(owner, body(List.of(first, second), 2, "wrong synthetic password")).andExpect(status().isForbidden())
      .andExpect(header().string("Cache-Control", "no-store"))
      .andExpect(jsonPath("$.code").value("DELETE_REAUTH_FAILED"));
    // An item in the Vault is not in Recently deleted, so the whole request is refused.
    permanently(owner, body(List.of(first, inVault), 2, PASSWORD)).andExpect(status().isNotFound())
      .andExpect(jsonPath("$.code").value("DELETE_SELECTION_UNAVAILABLE"));
    permanently(owner, body(List.of(first), 2, PASSWORD)).andExpect(status().isBadRequest());
    mvc
      .perform(post(ApiPaths.VAULT_RECENTLY_DELETED_DELETE).contentType(MediaType.APPLICATION_JSON)
        .content(body(List.of(first), 1, PASSWORD)))
      .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("DELETE_SESSION_REQUIRED"));
    assertThat(JsonPath.<List<String>>read(recentlyDeleted(owner), "$.items")).hasSize(2);

    String response = permanently(owner, body(List.of(first, second), 2, PASSWORD)).andExpect(status().isOk())
      .andExpect(jsonPath("$.deletedCount").value(2)).andReturn().getResponse().getContentAsString();
    assertThat(response).doesNotContain(PASSWORD);
    assertThat(JsonPath.<List<String>>read(recentlyDeleted(owner), "$.items")).isEmpty();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM vault_items WHERE id IN (?, ?)", Long.class,
      UUID.fromString(first), UUID.fromString(second))).isZero();
    recover(owner, first).andExpect(status().isNotFound());
  }

  @Test
  void pendingRemindersAreDroppedAndThePurgeDeletesOnlyItemsPastTheRetention() throws Exception {
    String owner = register("purge");
    String old = create(owner, "Old", null), recent = create(owner, "Recent", null), kept = create(owner, "Kept", null);
    jdbc.update("INSERT INTO expiry_notification_outbox (vault_item_id, expires_at, queued_at) VALUES (?, ?, ?)",
      UUID.fromString(old), OffsetDateTime.now(ZoneOffset.UTC).plusDays(1), OffsetDateTime.now(ZoneOffset.UTC));
    mvc.perform(delete(ApiPaths.VAULT_ITEMS + "/" + old).header("Authorization", "Bearer " + owner))
      .andExpect(status().isOk());
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM expiry_notification_outbox WHERE vault_item_id = ?",
      Long.class, UUID.fromString(old))).isZero();
    Instant oldDeletedAt = jdbc
      .queryForObject("SELECT deleted_at FROM vault_items WHERE id = ?", OffsetDateTime.class, UUID.fromString(old))
      .toInstant();

    // A moment later the second item goes; the purge runs just past thirty days after the first, so only it is due.
    Thread.sleep(50);
    mvc.perform(delete(ApiPaths.VAULT_ITEMS + "/" + recent).header("Authorization", "Bearer " + owner))
      .andExpect(status().isOk());
    Clock later = Clock.fixed(oldDeletedAt.plus(Duration.ofDays(30)).plusMillis(10), ZoneOffset.UTC);
    // Other tests share the database, so the count covers their items too; this owner's rows are checked below.
    assertThat(purges.run(later)).isPositive();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM vault_items WHERE id = ?", Long.class, UUID.fromString(old)))
      .isZero();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM vault_items WHERE id IN (?, ?)", Long.class,
      UUID.fromString(recent), UUID.fromString(kept))).isEqualTo(2);
    assertThat(ids(owner)).containsExactly(kept);
  }

  @Test
  void aDeletionDateWrittenBehindTheAnchorDoesNotHideTheItem() throws Exception {
    String owner = register("tampered");
    String item = create(owner, "Hidden by the database", null);
    jdbc.update("UPDATE vault_items SET deleted_at = ? WHERE id = ?", OffsetDateTime.now(ZoneOffset.UTC),
      UUID.fromString(item));
    // ADR-0036 §5: the row differs from the anchor, so it stays in the Vault list as unavailable and counts in search.
    String listed = mvc.perform(get(ApiPaths.VAULT_ITEMS).header("Authorization", "Bearer " + owner))
      .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
    assertThat(JsonPath.<List<String>>read(listed, "$[*].id")).containsExactly(item);
    assertThat(JsonPath.<List<Boolean>>read(listed, "$[*].unavailable")).containsExactly(true);
    String search = mvc
      .perform(post(ApiPaths.VAULT_SEARCH).header("Authorization", "Bearer " + owner)
        .contentType(MediaType.APPLICATION_JSON).content("{\"query\":\"\"}"))
      .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
    assertThat(JsonPath.<Integer>read(search, "$.missingItems")).isEqualTo(1);
    String deleted = recentlyDeleted(owner);
    assertThat(JsonPath.<List<Boolean>>read(deleted, "$.items[*].unavailable")).containsExactly(true);
  }

  private ResultActions recover(String token, String id) throws Exception {
    return mvc.perform(
      post(ApiPaths.VAULT_RECENTLY_DELETED + "/" + id + "/recover").header("Authorization", "Bearer " + token));
  }

  private String recentlyDeleted(String token) throws Exception {
    return mvc.perform(get(ApiPaths.VAULT_RECENTLY_DELETED).header("Authorization", "Bearer " + token))
      .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store")).andReturn().getResponse()
      .getContentAsString();
  }

  private ResultActions permanently(String token, String content) throws Exception {
    return mvc.perform(post(ApiPaths.VAULT_RECENTLY_DELETED_DELETE).header("Authorization", "Bearer " + token)
      .contentType(MediaType.APPLICATION_JSON).content(content));
  }

  private ResultActions batchDelete(String token, List<String> ids) throws Exception {
    return mvc.perform(post(ApiPaths.VAULT_BATCH_DELETE).header("Authorization", "Bearer " + token)
      .contentType(MediaType.APPLICATION_JSON).content(body(ids, ids.size(), PASSWORD)));
  }

  private ResultActions item(String token, String id) throws Exception {
    return mvc.perform(get(ApiPaths.VAULT_ITEMS + "/" + id).header("Authorization", "Bearer " + token));
  }

  private String reveal(String token, String id) throws Exception {
    return JsonPath
      .read(mvc.perform(post(ApiPaths.VAULT_ITEMS + "/" + id + "/reveal").header("Authorization", "Bearer " + token))
        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.password");
  }

  private static String body(List<String> ids, int confirmCount, String password) {
    ObjectNode node = JSON.createObjectNode();
    var list = node.putArray("itemIds");
    ids.forEach(list::add);
    return node.put("confirmCount", confirmCount).put("accountPassword", password).toString();
  }

  private List<String> ids(String token) throws Exception {
    return JsonPath.read(mvc.perform(get(ApiPaths.VAULT_ITEMS).header("Authorization", "Bearer " + token))
      .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$[*].id");
  }

  private String create(String token, String label, String url) throws Exception {
    ObjectNode node = JSON.createObjectNode().put("label", label).put("generate", true);
    if (url != null)
      node.put("url", url);
    return JsonPath.read(mvc
      .perform(post(ApiPaths.VAULT_ITEMS).header("Authorization", "Bearer " + token)
        .contentType(MediaType.APPLICATION_JSON).content(node.toString()))
      .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.id");
  }

  private String register(String prefix) {
    return accounts.register(prefix + "-" + UUID.randomUUID() + "@example.invalid", PASSWORD).token();
  }
}
