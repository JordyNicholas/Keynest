package dev.keynest.manager.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jayway.jsonpath.JsonPath;
import dev.keynest.manager.http.ApiPaths;
import dev.keynest.manager.testing.TestAccounts;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Batch delete (#468): password re-check, per-request cap, all-or-nothing ownership, fixed payload-free answers. */
@SpringBootTest(properties = "keynest.rate-limit.enabled=false")
@AutoConfigureMockMvc
class VaultBatchDeleteHttpIntegrationTest {
  private static final String PASSWORD = "Synthetic batch passphrase!42";
  private static final ObjectMapper JSON = new ObjectMapper();
  @Autowired
  MockMvc mvc;
  @Autowired
  TestAccounts accounts;

  @Test
  void deletesOnlyTheConfirmedItemsOfTheOwnerAfterThePasswordCheck() throws Exception {
    String owner = register("batch-owner");
    String other = register("batch-other");
    var mine = List.of(create(owner, "One"), create(owner, "Two"), create(owner, "Three"));
    String theirs = create(other, "Theirs");

    var deleted = delete(owner, body(List.of(mine.get(0), mine.get(1)), 2, PASSWORD)).andExpect(status().isOk())
      .andExpect(header().string("Cache-Control", "no-store")).andExpect(jsonPath("$.deletedCount").value(2))
      .andReturn().getResponse().getContentAsString();
    assertThat(deleted).doesNotContain(PASSWORD).doesNotContain(mine.get(0));
    assertThat(ids(owner)).containsExactly(mine.get(2));
    assertThat(ids(other)).containsExactly(theirs);
    // The same ids again are no longer this owner's items: refused, and the rest stays.
    refused(owner, body(List.of(mine.get(0)), 1, PASSWORD), 404, "DELETE_SELECTION_UNAVAILABLE");
    assertThat(ids(owner)).containsExactly(mine.get(2));
  }

  @Test
  void aWrongPasswordOrAnotherAccountsItemDeletesNothing() throws Exception {
    String owner = register("batch-guard-owner");
    String other = register("batch-guard-other");
    String first = create(owner, "First"), second = create(owner, "Second");
    String theirs = create(other, "Theirs");

    refused(owner, body(List.of(first, second), 2, "wrong synthetic password"), 403, "DELETE_REAUTH_FAILED");
    // One foreign id refuses the whole batch without saying which id failed.
    refused(owner, body(List.of(first, theirs), 2, PASSWORD), 404, "DELETE_SELECTION_UNAVAILABLE");
    refused(owner, body(List.of(first, UUID.randomUUID().toString()), 2, PASSWORD), 404,
      "DELETE_SELECTION_UNAVAILABLE");
    // Another owner with their own valid password cannot reach these items.
    refused(other, body(List.of(first, second), 2, PASSWORD), 404, "DELETE_SELECTION_UNAVAILABLE");
    assertThat(ids(owner)).containsExactlyInAnyOrder(first, second);
    assertThat(ids(other)).containsExactly(theirs);
  }

  @Test
  void malformedOversizedAndUnauthenticatedRequestsAreRefusedBeforeAnyChange() throws Exception {
    String owner = register("batch-shape");
    String item = create(owner, "Kept");
    String valid = body(List.of(item), 1, PASSWORD);
    var invalid = new ArrayList<String>(List.of("{}", "[]", "{not json", body(List.of(), 0, PASSWORD),
      body(List.of(item, item), 2, PASSWORD), body(List.of(item), 2, PASSWORD), body(List.of(item), 0, PASSWORD),
      body(List.of("not-a-uuid"), 1, PASSWORD), body(List.of(item), 1, ""), valid.replace("}", ",\"extra\":true}"),
      valid.replace("\"confirmCount\":1", "\"confirmCount\":\"1\""), valid + valid));
    invalid.add(JSON.createObjectNode().put("confirmCount", 1).put("accountPassword", PASSWORD).toString());
    for (String shape : invalid)
      refused(owner, shape, 400, "DELETE_INVALID_REQUEST");
    mvc.perform(post(ApiPaths.VAULT_BATCH_DELETE + "?itemIds=" + item).header("Authorization", "Bearer " + owner)
      .contentType(MediaType.APPLICATION_JSON).content(valid)).andExpect(status().isBadRequest());
    mvc.perform(post(ApiPaths.VAULT_BATCH_DELETE).header("Authorization", "Bearer " + owner)
      .contentType(MediaType.TEXT_PLAIN).content(valid)).andExpect(status().isBadRequest());

    var tooMany = new ArrayList<String>();
    for (int index = 0; index < 501; index++)
      tooMany.add(UUID.randomUUID().toString());
    refused(owner, body(tooMany, 501, PASSWORD), 413, "DELETE_LIMIT_EXCEEDED");
    refused(owner, body(List.of(item), 1, "x".repeat(70 * 1024)), 413, "DELETE_REQUEST_TOO_LARGE");

    mvc.perform(post(ApiPaths.VAULT_BATCH_DELETE).contentType(MediaType.APPLICATION_JSON).content(valid))
      .andExpect(status().isUnauthorized()).andExpect(header().string("Cache-Control", "no-store"))
      .andExpect(jsonPath("$.code").value("DELETE_SESSION_REQUIRED"));
    mvc.perform(post(ApiPaths.VAULT_BATCH_DELETE).header("Authorization", "Bearer not-a-session")
      .contentType(MediaType.APPLICATION_JSON).content(valid)).andExpect(status().isUnauthorized());
    assertThat(ids(owner)).containsExactly(item);
  }

  @Test
  void theCapItselfIsAccepted() throws Exception {
    String owner = register("batch-cap");
    var full = new ArrayList<String>();
    for (int index = 0; index < 500; index++)
      full.add(UUID.randomUUID().toString());
    // 500 ids pass the shape check; none is this owner's, so the batch is refused as a whole.
    refused(owner, body(full, 500, PASSWORD), 404, "DELETE_SELECTION_UNAVAILABLE");
  }

  private void refused(String token, String content, int status, String code) throws Exception {
    var response = delete(token, content).andExpect(status().is(status))
      .andExpect(header().string("Cache-Control", "no-store")).andExpect(jsonPath("$.code").value(code)).andReturn()
      .getResponse().getContentAsString();
    assertThat(response).doesNotContain(PASSWORD);
  }

  private ResultActions delete(String token, String content) throws Exception {
    return mvc.perform(post(ApiPaths.VAULT_BATCH_DELETE).header("Authorization", "Bearer " + token)
      .contentType(MediaType.APPLICATION_JSON).content(content));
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

  private String create(String token, String label) throws Exception {
    return JsonPath.read(mvc
      .perform(post(ApiPaths.VAULT_ITEMS).header("Authorization", "Bearer " + token)
        .contentType(MediaType.APPLICATION_JSON).content("{\"label\":\"" + label + "\",\"generate\":true}"))
      .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.id");
  }

  private String register(String prefix) {
    return accounts.register(prefix + "-" + UUID.randomUUID() + "@example.invalid", PASSWORD).token();
  }
}
