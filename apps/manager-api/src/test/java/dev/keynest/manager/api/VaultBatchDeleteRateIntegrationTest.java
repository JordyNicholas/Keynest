package dev.keynest.manager.api;

import dev.keynest.manager.http.ApiPaths;
import dev.keynest.manager.testing.TestAccounts;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Batch delete checks the account password, so it is throttled like the other password-checking routes. */
@SpringBootTest(properties = {"keynest.rate-limit.enabled=true", "keynest.rate-limit.limit=2"})
@AutoConfigureMockMvc
class VaultBatchDeleteRateIntegrationTest {
  @Autowired
  MockMvc mvc;
  @Autowired
  TestAccounts accounts;

  @Test
  void repeatedPasswordAttemptsAreThrottledWithNoStore() throws Exception {
    String bearer = "Bearer " + accounts
      .register("batch-rate-" + UUID.randomUUID() + "@example.invalid", "Synthetic batch passphrase!42").token();
    String body = "{\"itemIds\":[\"" + UUID.randomUUID()
      + "\"],\"confirmCount\":1,\"accountPassword\":\"wrong synthetic password\"}";
    for (int attempt = 0; attempt < 3; attempt++) {
      var result = mvc.perform(post(ApiPaths.VAULT_BATCH_DELETE).header("Authorization", bearer)
        .contentType(MediaType.APPLICATION_JSON).content(body).with(request -> {
          request.setRemoteAddr("198.18.1.77");
          return request;
        })).andExpect(header().string("Cache-Control", "no-store"));
      if (attempt < 2)
        result.andExpect(status().isForbidden());
      else
        result.andExpect(status().isTooManyRequests()).andExpect(header().exists("Retry-After"));
    }
  }
}
