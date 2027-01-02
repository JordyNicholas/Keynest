package dev.keynest.manager.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

import dev.keynest.manager.ManagerApiApplication;
import dev.keynest.manager.helper.HelperTestAccess;
import dev.keynest.manager.http.ApiPaths;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

/** Off is the default, off means off, and turning it on takes everything it needs (ADR-0047 §9). */
@SpringBootTest(properties = {"keynest.rate-limit.enabled=false", "keynest.browser-session.enabled=true",
  "keynest.browser-session.origin=https://keynest.example", "keynest.agent-tools.enabled=true",
  "spring.datasource.url=jdbc:h2:mem:agent-run-switch;MODE=PostgreSQL;DB_CLOSE_DELAY=-1"})
@AutoConfigureMockMvc
class AgentRunSwitchTest {
  @Autowired
  MockMvc http;
  @Autowired
  JdbcTemplate jdbc;
  @Autowired
  RouteAccessCatalog catalog;
  @Autowired
  ApplicationContext context;

  @Test
  void everyRouteIsMissing() throws Exception {
    int routes = 0;
    for (RouteAccessCatalog.Route route : catalog.routes()) {
      if (!route.pattern().startsWith(ApiPaths.ACCOUNT_AGENT_RUNS)
        && !route.pattern().startsWith(ApiPaths.HELPER + "/"))
        continue;
      routes++;
      String path = route.pattern().replace("{id}", UUID.randomUUID().toString());
      for (String origin : List.of("", "https://evil.example")) {
        var asked = request(HttpMethod.valueOf(route.method()), path).header("Authorization", "Bearer x");
        var answer = http.perform(origin.isEmpty() ? asked : asked.header("Sec-Fetch-Site", "cross-site")).andReturn()
          .getResponse();
        assertThat(answer.getStatus()).as(path).isEqualTo(404);
        assertThat(answer.getContentAsString()).isEqualTo("{\"error\":\"agent_runs_off\"}");
        assertThat(answer.getHeader("Cache-Control")).contains("no-store");
      }
    }
    assertThat(routes).isEqualTo(18);
  }

  @Test
  void aStartWithTheSwitchOffLeavesOnlyTheHelpersNamesAndTheReceipts() {
    UUID owner = UUID.randomUUID();
    UUID helper = UUID.randomUUID();
    UUID connection = UUID.randomUUID();
    var now = OffsetDateTime.now(ZoneOffset.UTC);
    byte[] any = new byte[64];
    jdbc.update("INSERT INTO users (id,email,password_hash,created_at,legacy_access_granted) VALUES (?,?,'x',?,TRUE)",
      owner, owner + "@example.invalid", now);
    jdbc.update("INSERT INTO agent_helpers (id, owner_id, sealed_details, row_version, created_at) VALUES (?,?,?,1,?)",
      helper, owner, any, now);
    jdbc.update(
      "INSERT INTO agent_helper_sessions (helper_id, owner_id, kind, digest, sealed_details, row_version, "
        + "started_at, expires_at) VALUES (?,?,'SESSION',?,?,1,?,?)",
      helper, owner, new byte[32], any, now, now.plusHours(1));
    jdbc.update("INSERT INTO agent_tasks (id, owner_id, helper_id, state, sealed_details, row_version, reported_at, "
      + "allowed_at) VALUES (?,?,?,'ALLOWED',?,1,?,?)", UUID.randomUUID(), owner, helper, any, now, now);
    jdbc.update("INSERT INTO agent_connections (id, owner_id, client_id, name, scope, resource, return_address, "
      + "approved_at, expires_at, code_expires_at, exchanged_at, token_digest) VALUES (?,?,'c','n','s','r','a',?,?,?,?,?)",
      connection, owner, now, now.plusDays(7), now, now, new byte[32]);
    jdbc.update("INSERT INTO agent_ask_permissions (connection_id, owner_id, sealed_details, row_version, allowed_at, "
      + "expires_at) VALUES (?,?,?,1,?,?)", connection, owner, any, now, now.plusDays(1));
    // One that waits, which nobody can open, and a receipt.
    for (String state : List.of("WAITING", "DECLINED"))
      jdbc.update(
        "INSERT INTO agent_runs (id, owner_id, connection_id, helper_id, task_id, state, sealed_details, "
          + "row_version, asked_at, ends_at, ended_at) VALUES (?,?,?,?,?,?,?,1,?,?,?)",
        UUID.randomUUID(), owner, connection, helper, UUID.randomUUID(), state, any, now,
        state.equals("WAITING") ? now.plusMinutes(9) : null, state.equals("WAITING") ? null : now);
    HelperTestAccess.start(context);
    assertThat(jdbc.queryForList("SELECT state FROM agent_runs", String.class)).containsExactly("DECLINED");
    for (String table : List.of("agent_helper_sessions", "agent_tasks", "agent_ask_permissions"))
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class)).as(table).isZero();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_helpers", Integer.class)).isEqualTo(1);
  }

  @Test
  void turningItOnWithoutWhatItNeedsStopsTheStart() {
    String runs = "keynest.agent-runs.enabled=true";
    String unreviewed = "keynest.agent-runs.unreviewed=made-up-logins-only";
    String agents = "keynest.agent-tools.enabled=true";
    String browser = "keynest.browser-session.enabled=true";
    String origin = "keynest.browser-session.origin=https://keynest.example";
    refused("needs agent tools", runs, unreviewed, browser, origin);
    refused("needs agent tools", runs, unreviewed);
    for (String typed : List.of("", "keynest.agent-runs.unreviewed=true",
      "keynest.agent-runs.unreviewed=MADE-UP-LOGINS-ONLY", "keynest.agent-runs.unreviewed=made-up-logins-only!"))
      refused("KEYNEST_AGENT_RUNS_UNREVIEWED=made-up-logins-only", runs, agents, browser, origin, typed);
    // The sentence alone turns nothing on.
    start(unreviewed, agents, browser, origin).close();
  }

  private static void refused(String reason, String... settings) {
    assertThatThrownBy(() -> start(settings).close()).rootCause().isInstanceOf(IllegalStateException.class)
      .hasMessageContaining(reason);
  }

  private static org.springframework.context.ConfigurableApplicationContext start(String... settings) {
    List<String> args = new ArrayList<>(
      List.of("--spring.main.banner-mode=off", "--spring.datasource.url=jdbc:h2:mem:agent-run-start-"
        + UUID.randomUUID() + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1"));
    for (String setting : settings)
      if (!setting.isEmpty())
        args.add("--" + setting);
    return new SpringApplicationBuilder(ManagerApiApplication.class).web(WebApplicationType.NONE)
      .run(args.toArray(String[]::new));
  }
}
