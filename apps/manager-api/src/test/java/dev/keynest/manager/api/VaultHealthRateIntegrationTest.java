package dev.keynest.manager.api;

import dev.keynest.manager.http.ApiPaths;
import dev.keynest.manager.testing.TestAccounts;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** ADR-0028 §3: the health check opens the whole Vault, so it joins the rate-limited POST routes. */
@SpringBootTest(properties = {"keynest.rate-limit.enabled=true", "keynest.rate-limit.limit=2"})
@AutoConfigureMockMvc
class VaultHealthRateIntegrationTest {
  @Autowired
  MockMvc mvc;
  @Autowired
  TestAccounts accounts;

  @Test
  void repeatedChecksAreThrottledWithNoStore() throws Exception {
    String bearer = "Bearer " + accounts
      .register("health-rate-" + UUID.randomUUID() + "@example.invalid", "Synthetic health passphrase!42").token();
    for (int attempt = 0; attempt < 3; attempt++) {
      var result = mvc.perform(post(ApiPaths.VAULT_HEALTH).header("Authorization", bearer).with(request -> {
        request.setRemoteAddr("198.18.1.78");
        return request;
      })).andExpect(header().string("Cache-Control", "no-store"));
      if (attempt < 2)
        result.andExpect(status().isOk());
      else
        result.andExpect(status().isTooManyRequests()).andExpect(header().exists("Retry-After"));
    }
  }
}
