package dev.keynest.manager;

import dev.keynest.manager.http.ApiPaths;
import dev.keynest.manager.security.SecurityEventStore;
import dev.keynest.manager.testing.TestAccounts;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/** ADR-0027 required evidence 3: when the event store takes nothing, every response stays exactly the same. */
@SpringBootTest
@AutoConfigureMockMvc
@DirtiesContext
class SecurityEventDropIntegrationTest {
  @Autowired
  MockMvc mockMvc;
  @Autowired
  TestAccounts accounts;
  @Autowired
  SecurityEventStore store;
  @Autowired
  JdbcTemplate jdbc;

  @Test
  void droppedEventsNeverChangeAResponse() throws Exception {
    String token = accounts.register("drop-owner@example.test", "MasterPassphrase!42").token();
    var before = responses(token);
    store.flush();
    long rows = jdbc.queryForObject("SELECT COUNT(*) FROM security_events", Long.class);
    long dropped = store.dropped();

    // A closed store refuses every event, as a full queue does.
    store.close();
    var after = responses(token);

    assertThat(after).isEqualTo(before);
    assertThat(store.dropped()).isEqualTo(dropped + after.size());
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM security_events", Long.class)).isEqualTo(rows);
  }

  private java.util.List<String> responses(String token) throws Exception {
    var list = mockMvc.perform(get(ApiPaths.VAULT_ITEMS).header("Authorization", "Bearer " + token)).andReturn()
      .getResponse();
    var me = mockMvc.perform(post(ApiPaths.AUTH_ME).header("Authorization", "Bearer " + token)).andReturn()
      .getResponse();
    var refused = mockMvc.perform(get(ApiPaths.VAULT_ITEMS).header("Authorization", "Bearer not-a-session")).andReturn()
      .getResponse();
    return java.util.List.of(list.getStatus() + " " + list.getContentAsString(), String.valueOf(me.getStatus()),
      refused.getStatus() + " " + refused.getContentAsString());
  }
}
