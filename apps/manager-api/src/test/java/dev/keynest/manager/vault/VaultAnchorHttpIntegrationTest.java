package dev.keynest.manager.vault;

import com.jayway.jsonpath.JsonPath;
import dev.keynest.manager.http.ApiPaths;
import dev.keynest.manager.testing.TestAccounts;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.is;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * ADR-0025 §2 over HTTP: a write the anchor cannot record answers {@code VAULT_ANCHOR_UNAVAILABLE} and changes nothing;
 * a write that committed without its commit record answers {@code VAULT_WRITE_UNCERTAIN}; an item that differs from
 * the anchor answers {@code VAULT_ITEM_UNAVAILABLE} and is marked unavailable in lists. All are fixed codes that are
 * never cached.
 */
@SpringBootTest(properties = {"keynest.vault.anchor.enabled=true", "keynest.rate-limit.enabled=false"})
@AutoConfigureMockMvc
class VaultAnchorHttpIntegrationTest {

  @Autowired
  MockMvc mockMvc;
  @Autowired
  VaultAnchor anchor;
  @Autowired
  VaultItemRepository items;
  @Autowired
  TestAccounts accounts;
  @Autowired
  JdbcTemplate jdbc;

  @AfterEach
  void clearFaults() {
    anchor.faults(step -> {
    });
  }

  @Test
  void aWriteTheAnchorCannotRecordAnswersUnavailableAndChangesNothing() throws Exception {
    String token = accounts.register(UUID.randomUUID() + "@example.test", "MasterPassphrase!42").token();
    long before = items.count();
    anchor.faults(step -> {
      if (step == VaultAnchor.Step.PENDING)
        throw new IllegalStateException("simulated");
    });

    create(token, "Refused").andExpect(status().isServiceUnavailable())
      .andExpect(jsonPath("$.code", is("VAULT_ANCHOR_UNAVAILABLE")))
      .andExpect(header().string("Cache-Control", "no-store"));
    assertThat(items.count()).isEqualTo(before);
  }

  @Test
  void aWriteThatCommittedWithoutItsRecordAnswersUncertain() throws Exception {
    String token = accounts.register(UUID.randomUUID() + "@example.test", "MasterPassphrase!42").token();
    String id = JsonPath.read(
      create(token, "Original").andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.id");
    anchor.faults(step -> {
      if (step == VaultAnchor.Step.COMMIT)
        throw new IllegalStateException("simulated");
    });

    mockMvc
      .perform(put(ApiPaths.vaultItem(id)).header("Authorization", "Bearer " + token)
        .contentType(MediaType.APPLICATION_JSON).content("""
          {"label":"Renamed","url":"https://example.test","username":"someone"}
          """))
      .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code", is("VAULT_WRITE_UNCERTAIN")))
      .andExpect(header().string("Cache-Control", "no-store"));
    assertThat(items.findById(UUID.fromString(id)).orElseThrow().getLabel()).isEqualTo("Renamed");
  }

  @Test
  void anItemThatDiffersFromTheAnchorAnswersUnavailableAndIsMarkedInLists() throws Exception {
    String token = accounts.register(UUID.randomUUID() + "@example.test", "MasterPassphrase!42").token();
    String id = JsonPath.read(
      create(token, "Original").andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.id");
    String gone = JsonPath
      .read(create(token, "Gone").andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.id");
    jdbc.update("UPDATE vault_items SET label = ? WHERE id = ?", "Changed behind the API", UUID.fromString(id));
    jdbc.update("DELETE FROM vault_items WHERE id = ?", UUID.fromString(gone));

    mockMvc.perform(post(ApiPaths.vaultItemReveal(id)).header("Authorization", "Bearer " + token))
      .andExpect(status().isConflict()).andExpect(jsonPath("$.code", is("VAULT_ITEM_UNAVAILABLE")))
      .andExpect(header().string("Cache-Control", "no-store"));
    mockMvc.perform(get(ApiPaths.vaultItem(id)).header("Authorization", "Bearer " + token))
      .andExpect(status().isConflict()).andExpect(jsonPath("$.code", is("VAULT_ITEM_UNAVAILABLE")));

    String page = mockMvc
      .perform(post(ApiPaths.VAULT_SEARCH).header("Authorization", "Bearer " + token)
        .contentType(MediaType.APPLICATION_JSON).content("{}"))
      .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].id", is(id)))
      .andExpect(jsonPath("$.items[0].unavailable", is(true))).andExpect(jsonPath("$.missingItems", is(1))).andReturn()
      .getResponse().getContentAsString();
    assertThat(page).doesNotContain("Changed behind the API");
    mockMvc.perform(get(ApiPaths.VAULT_OVERVIEW).header("Authorization", "Bearer " + token)).andExpect(status().isOk())
      .andExpect(jsonPath("$.missingItems", is(1))).andExpect(jsonPath("$.recent[0].unavailable", is(true)));
    String listed = mockMvc.perform(get(ApiPaths.VAULT_ITEMS).header("Authorization", "Bearer " + token))
      .andExpect(status().isOk()).andExpect(jsonPath("$.length()", is(2))).andReturn().getResponse()
      .getContentAsString();
    assertThat(listed).contains(gone).doesNotContain("Changed behind the API");
  }

  private ResultActions create(String token, String label) throws Exception {
    return mockMvc.perform(post(ApiPaths.VAULT_ITEMS).header("Authorization", "Bearer " + token)
      .contentType(MediaType.APPLICATION_JSON).content("""
        {"label":"%s","url":"https://example.test","username":"someone","generate":true}
        """.formatted(label)));
  }
}
