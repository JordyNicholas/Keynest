package dev.keynest.manager.vault;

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

import static org.hamcrest.Matchers.is;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * ADR-0031 §4: the comparison of a backup passphrase with the account password answers whether a guess is that
 * password, so each owner gets a bounded number per window on create and update together, whatever session asks, and
 * other owners are not affected.
 */
@SpringBootTest(properties = {"keynest.rate-limit.enabled=true", "keynest.rate-limit.limit=3",
  "keynest.rate-limit.window-seconds=60"})
@AutoConfigureMockMvc
class VaultBackupPassphraseCheckLimitIntegrationTest {
  private static final String MASTER = "MasterPassphrase!42 limit";

  @Autowired
  MockMvc mvc;
  @Autowired
  TestAccounts accounts;

  @Test
  void eachOwnerHasABoundedNumberOfComparisonsPerWindow() throws Exception {
    String email = "kinds-limit-" + UUID.randomUUID() + "@example.invalid";
    String first = accounts.register(email, MASTER).token();
    String id = JsonPath.read(
      create(first, "first guess passphrase").andExpect(status().isOk()).andReturn().getResponse().getContentAsString(),
      "$.id");
    mvc
      .perform(put(ApiPaths.VAULT_ITEMS + "/" + id).header("Authorization", "Bearer " + first)
        .contentType(MediaType.APPLICATION_JSON).content("{\"password\":\"second guess passphrase\"}"))
      .andExpect(status().isOk());
    create(first, "third guess passphrase").andExpect(status().isOk());
    // A candidate the kind's rules refuse is never compared, so it uses none of the budget.
    create(first, "too short").andExpect(status().isBadRequest())
      .andExpect(jsonPath("$.code", is("VAULT_PASSWORD_POLICY")));
    // The fourth comparison in the window is refused before any hashing, on create and on update alike.
    create(first, MASTER).andExpect(status().isTooManyRequests()).andExpect(header().string("Retry-After", "60"))
      .andExpect(header().string("Cache-Control", "no-store"))
      .andExpect(jsonPath("$.code", is("VAULT_PASSWORD_CHECK_LIMITED")));
    mvc
      .perform(put(ApiPaths.VAULT_ITEMS + "/" + id).header("Authorization", "Bearer " + first)
        .contentType(MediaType.APPLICATION_JSON).content("{\"password\":\"fifth guess passphrase\"}"))
      .andExpect(status().isTooManyRequests());
    // A generated passphrase and other kinds need no comparison.
    mvc.perform(
      post(ApiPaths.VAULT_ITEMS).header("Authorization", "Bearer " + first).contentType(MediaType.APPLICATION_JSON)
        .content("{\"label\":\"Gen\",\"kind\":\"backup-passphrase\",\"generate\":true}"))
      .andExpect(status().isOk());
    // Another owner has their own budget.
    String other = accounts.register("kinds-limit-other-" + UUID.randomUUID() + "@example.invalid", MASTER).token();
    create(other, MASTER).andExpect(status().isBadRequest())
      .andExpect(jsonPath("$.violations[0]", is(VaultService.SAME_AS_ACCOUNT_PASSWORD)));
  }

  private org.springframework.test.web.servlet.ResultActions create(String token, String secret) throws Exception {
    return mvc.perform(
      post(ApiPaths.VAULT_ITEMS).header("Authorization", "Bearer " + token).contentType(MediaType.APPLICATION_JSON)
        .content("{\"label\":\"Disk %s\",\"kind\":\"backup-passphrase\",\"password\":\"%s\"}"
          .formatted(UUID.randomUUID(), secret)));
  }
}
