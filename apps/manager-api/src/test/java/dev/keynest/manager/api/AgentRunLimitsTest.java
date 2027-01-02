package dev.keynest.manager.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;

import dev.keynest.manager.helper.HelperTasks;
import dev.keynest.manager.helper.Helpers;
import dev.keynest.manager.http.ApiPaths;
import dev.keynest.manager.limits.RateLimitWindows;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** How often a helper may ask, and what the routes answer when something behind them is down (ADR-0047 §6). */
@SpringBootTest(properties = {"keynest.rate-limit.enabled=true", "keynest.rate-limit.requests-per-minute=1000",
  "keynest.second-factor.setup-enabled=true", "keynest.browser-session.enabled=true",
  "keynest.browser-session.origin=https://keynest.example", "keynest.agent-tools.enabled=true",
  "keynest.agent-runs.enabled=true", "keynest.agent-runs.unreviewed=made-up-logins-only",
  "spring.datasource.url=jdbc:h2:mem:agent-run-limits;MODE=PostgreSQL;DB_CLOSE_DELAY=-1"})
@AutoConfigureMockMvc
class AgentRunLimitsTest extends AgentRunHttpSupport {
  @MockitoSpyBean
  RateLimitWindows windows;
  @MockitoSpyBean
  HelperTasks tasks;
  @MockitoSpyBean
  Helpers helperSpy;
  @Autowired
  PlatformTransactionManager transactions;

  @Test
  void aHelperAndAnAddressEachHaveTheirLimit() throws Exception {
    Ready as = ready();
    Running one = started(as, "One");
    Running two = started(as, "Two");
    int answered = 0;
    MockHttpServletResponse last = null;
    for (int i = 0; i < 61; i++) {
      last = report(one);
      if (last.getStatus() == 200)
        answered++;
    }
    // A minute can end in between, but not twice.
    assertThat(answered).isBetween(30, 60);
    while (last.getStatus() == 200)
      last = report(one);
    assertThat(last.getStatus()).isEqualTo(429);
    assertThat(last.getHeader("Retry-After")).isEqualTo("60");
    assertThat(report(two).getStatus()).as("the owner's other helper").isEqualTo(200);
    // Unknown sessions count against the address before any is looked up.
    int refused = 0;
    var stranger = new Running(UUID.randomUUID(), "keynest_helper_" + "A".repeat(43));
    for (int i = 0; i < 620 && refused == 0; i++)
      if (report(stranger).getStatus() == 429)
        refused++;
    assertThat(refused).isPositive();
  }

  @Test
  void nothingIsAnsweredWhenTheLimitsCannotBeChecked() throws Exception {
    Running helper = started(ready(), "One");
    doReturn(RateLimitWindows.Outcome.UNAVAILABLE).when(windows).hit(eq("helper"), anyString(), anyInt());
    var refused = report(helper);
    assertThat(refused.getStatus()).isEqualTo(503);
    assertThat(refused.getHeader("Retry-After")).isEqualTo("1");
    // Using a start code has the ordinary limit of every other unauthenticated route.
    assertThat(ApiPaths.RATE_LIMITED_POSTS).contains(ApiPaths.HELPER_SESSION, ApiPaths.ACCOUNT_AGENT_RUNS_OPTIONS,
      ApiPaths.ACCOUNT_HELPERS_START, ApiPaths.ACCOUNT_TASK_ALLOW, ApiPaths.ACCOUNT_ASKING_ALLOW);
  }

  /** A failure says nothing about its cause, keeps what was there and isn't a wrong answer. */
  @Test
  void aFailureBehindARouteIsAFixedAnswer() throws Exception {
    Ready as = ready();
    Running helper = started(as, "One");
    reported(helper, entry("deploy", "A"));
    var task = shown(as.browser(), "deploy");
    UUID login = item(as.browser(), "One", SECRET, null);
    String answer = answer(as, task(task, "A", login));
    var down = new DataAccessResourceFailureException("canary-database-detail");
    // Both need a transaction around them, also to be told what to do.
    new TransactionTemplate(transactions).executeWithoutResult(status -> {
      doThrow(down).when(tasks).report(ArgumentMatchers.any(), ArgumentMatchers.any());
      doThrow(down).when(tasks).allow(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.anyLong(),
        ArgumentMatchers.any());
    });
    doThrow(down).when(tasks).disallow(ArgumentMatchers.any(), ArgumentMatchers.any());
    var reported = report(helper, entry("deploy", "B"));
    assertThat(reported.getStatus()).isEqualTo(503);
    assertThat(reported.getContentAsString()).isEqualTo("{\"error\":\"HELPER_FAILED\"}");
    doThrow(down).when(helperSpy).find(ArgumentMatchers.any());
    doThrow(down).when(helperSpy).exchange(ArgumentMatchers.any());
    for (var refused : java.util.List.of(send(helperPost(ApiPaths.HELPER_END, helper.session(), "")),
      send(exchange("keynest_start_" + "A".repeat(43))))) {
      assertThat(refused.getStatus()).isEqualTo(503);
      assertThat(refused.getContentAsString()).isEqualTo("{\"error\":\"HELPER_FAILED\"}");
    }
    doThrow(down).when(tasks).list(ArgumentMatchers.any());
    for (var refused : java.util.List.of(send(browserGet(RUNS, as.browser())),
      confirm(as.browser(), task(task, "A", login), answer), options(as.browser(), task(task, "A", login)),
      send(browserPost(RUNS + "/tasks/" + task.path("id").asText() + "/disallow", as.browser(), json())))) {
      assertThat(refused.getStatus()).isEqualTo(503);
      assertThat(refused.getContentAsString()).isEqualTo("{\"error\":\"AGENT_RUN_FAILED\"}");
    }
    assertThat(wrongAnswers(as.owner())).isZero();
    org.mockito.Mockito.doCallRealMethod().when(tasks).list(ArgumentMatchers.any());
    assertThat(shown(as.browser(), "deploy").path("state").asText()).isEqualTo("NEW");
  }
}
