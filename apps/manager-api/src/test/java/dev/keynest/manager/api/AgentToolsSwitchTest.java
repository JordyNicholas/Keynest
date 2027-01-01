package dev.keynest.manager.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import dev.keynest.manager.agent.AgentTestAccess;
import dev.keynest.manager.http.ApiPaths;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** Off is the default, and off means off: every agent route is missing, and a start ends what was connected. */
@SpringBootTest(properties = {"keynest.rate-limit.enabled=false",
  "spring.datasource.url=jdbc:h2:mem:agent-tools-switch;MODE=PostgreSQL;DB_CLOSE_DELAY=-1"})
@AutoConfigureMockMvc
class AgentToolsSwitchTest {
  @Autowired
  MockMvc http;
  @Autowired
  JdbcTemplate jdbc;
  @Autowired
  ApplicationContext context;

  @Test
  void everyAgentRouteIsMissing() throws Exception {
    String id = "/" + UUID.randomUUID();
    for (MockHttpServletRequestBuilder request : List.of(post(ApiPaths.MCP), get(ApiPaths.MCP),
      get(ApiPaths.MCP_METADATA), get(ApiPaths.AGENT_ISSUER_METADATA), post(ApiPaths.AGENTS_TOKEN),
      post(ApiPaths.AGENTS_REVOKE), get(ApiPaths.ACCOUNT_AGENTS), post(ApiPaths.ACCOUNT_AGENTS_CHECK),
      post(ApiPaths.ACCOUNT_AGENTS_APPROVE), post(ApiPaths.ACCOUNT_AGENTS + id + "/disconnect"),
      post(ApiPaths.ACCOUNT_AGENTS_ADDED), post(ApiPaths.ACCOUNT_AGENTS_ADDED + id + "/remove"))) {
      var answer = http.perform(request.header("Authorization", "Bearer kna_x")).andReturn().getResponse();
      assertThat(answer.getStatus()).isEqualTo(404);
      assertThat(answer.getContentAsString()).isEqualTo("{\"error\":\"agent_tools_off\"}");
    }
  }

  @Test
  void aStartWithTheSwitchOffEndsEveryConnection() throws Exception {
    UUID owner = UUID.randomUUID();
    UUID connection = UUID.randomUUID();
    var now = OffsetDateTime.now(ZoneOffset.UTC);
    jdbc.update("INSERT INTO users (id,email,password_hash,created_at,legacy_access_granted) VALUES (?,?,'x',?,TRUE)",
      owner, owner + "@example.invalid", now);
    jdbc.update("INSERT INTO agent_connections (id, owner_id, client_id, name, scope, resource, return_address, "
      + "approved_at, expires_at, code_expires_at, exchanged_at, token_digest) VALUES (?,?,'c','n','s','r','a',?,?,?,?,?)",
      connection, owner, now, now.plusDays(7), now, now, new byte[32]);
    AgentTestAccess.start(context);
    var row = jdbc.queryForMap("SELECT end_reason, token_digest FROM agent_connections WHERE id = ?", connection);
    assertThat(row.get("end_reason")).isEqualTo("SWITCHED_OFF");
    assertThat(row.get("token_digest")).isNull();
  }
}
