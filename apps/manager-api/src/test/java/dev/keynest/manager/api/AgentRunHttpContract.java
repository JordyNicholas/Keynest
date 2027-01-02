package dev.keynest.manager.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.keynest.manager.auth.secondfactor.TestAuthenticator;
import dev.keynest.manager.helper.HelperTestAccess;
import dev.keynest.manager.helper.Runs.Refused;
import dev.keynest.manager.http.ApiPaths;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * ADR-0047 build step 2, on H2 and PostgreSQL: an agent asks, the owner approves exactly one plan with a passkey, and the
 * helper gets the secrets once; and everything that stops it. The agent is a test that calls the service, because no
 * route leads there yet; the owner and the helper use theirs. {@code AgentRunReleaseLoggingTest} runs every case again and
 * looks for what is private in the log and in the stored events.
 */
@SpringBootTest(properties = {"keynest.rate-limit.enabled=false", "keynest.second-factor.setup-enabled=true",
  "keynest.login-throttle.failure-limit=50", "keynest.browser-session.enabled=true",
  "keynest.browser-session.origin=https://keynest.example", "keynest.browser-session.lifetime=7d",
  "keynest.browser-session.idle-timeout=8h", "keynest.run-tokens.enabled=true", "keynest.agent-tools.enabled=true",
  "keynest.agent-runs.enabled=true", "keynest.agent-runs.unreviewed=made-up-logins-only"})
@AutoConfigureMockMvc
abstract class AgentRunHttpContract extends AgentRunHttpSupport {
  static final String TOKEN = "sk_synthetic_canary_0123456789";
  static final String TITLE = "Canary hosting 51e7";
  private static final String NEXT_PASSWORD = "Another synthetic passphrase!43";
  private static final String NOT_READY = "{\"error\":\"HELPER_RUN_NOT_READY\"}";
  private static final String WITHDRAWN = "{\"error\":\"HELPER_RUN_WITHDRAWN\"}";

  @Autowired
  ApplicationContext context;

  /** An owner with a started helper, one allowed task with one login, and an agent that may ask. */
  record Set(Ready as, Running helper, UUID agent, UUID login) {
    Owner owner() {
      return as.owner();
    }

    Signed browser() {
      return as.browser();
    }
  }

  Set set() throws Exception {
    Ready as = ready();
    Running helper = started(as, HELPER_NAME);
    reported(helper, entry(TASK_NAME, VARIABLE));
    UUID login = item(as.browser(), TITLE, TOKEN, "api-token");
    assertThat(taken(as, task(shown(as.browser(), TASK_NAME), VARIABLE, login)).getStatus()).isEqualTo(200);
    UUID agent = agent(as.owner());
    assertThat(taken(as, asking(agent, 7)).getStatus()).isEqualTo(200);
    return new Set(as, helper, agent, login);
  }

  static ObjectNode found() {
    return found(entry(TASK_NAME, VARIABLE));
  }

  /** A request whose files the helper reported, so that the owner can approve it. */
  UUID waiting(Set of) throws Exception {
    // The test's clock stands still by itself, and requests have an order.
    CLOCK.advance(1);
    UUID run = asked(of.owner(), of.agent(), TASK_NAME);
    assertThat(files(of.helper(), run, found()).getContentAsString()).isEqualTo("{\"state\":\"WAITING\"}");
    return run;
  }

  UUID approved(Set of) throws Exception {
    UUID run = waiting(of);
    var approved = taken(of.as(), approval(of.browser(), run));
    assertThat(approved.getStatus()).as(approved.getContentAsString()).isEqualTo(200);
    return run;
  }

  UUID running(Set of) throws Exception {
    UUID run = approved(of);
    assertThat(pickUp(of.helper(), run, found()).getStatus()).isEqualTo(200);
    return run;
  }

  // ---- the whole way -------------------------------------------------------------------------------------------------

  @Test
  void anApprovedRunGetsItsLoginOnceAndTheAgentLearnsOnlyHowItEnded() throws Exception {
    Set of = set();
    UUID run = asked(of.owner(), of.agent(), TASK_NAME);
    assertThat(told(of.owner(), of.agent(), run)).isEqualTo("waiting");
    JsonNode checking = run(of.browser(), run);
    assertThat(checking.path("state").asText()).isEqualTo("ASKED");
    assertThat(error(options(of.browser(), approval(of.browser(), run)))).isEqualTo("AGENT_RUN_STILL_CHECKING");
    assertThat(work(of.helper()).toString())
      .isEqualTo("{\"check\":[{\"run\":\"" + run + "\",\"task\":\"" + TASK_NAME + "\"}],\"ready\":[]}");
    assertThat(files(of.helper(), run, found()).getStatus()).isEqualTo(200);
    assertThat(work(of.helper()).toString()).isEqualTo("{\"check\":[],\"ready\":[]}");

    JsonNode page = run(of.browser(), run);
    assertThat(page.path("state").asText()).isEqualTo("WAITING");
    assertThat(page.path("task").asText()).isEqualTo(TASK_NAME);
    assertThat(page.path("agent").asText()).isEqualTo("Claude Code");
    assertThat(page.path("helper").asText()).isEqualTo(HELPER_NAME);
    assertThat(page.path("program").asText()).isEqualTo(PROGRAM);
    assertThat(page.path("arguments").toString()).isEqualTo("[\"deploy.mjs\",\"" + ARGUMENT + "\"]");
    assertThat(page.path("logins").path(VARIABLE).path("title").asText()).isEqualTo(TITLE);
    assertThat(page.path("lastApproved").isNull()).isTrue();
    assertThat(page.toString()).doesNotContain(TOKEN);
    assertThat(pickUp(of.helper(), run, found()).getContentAsString()).as("not approved").isEqualTo(NOT_READY);

    var approved = taken(of.as(), approval(of.browser(), run));
    assertThat(approved.getStatus()).as(approved.getContentAsString()).isEqualTo(200);
    assertThat(told(of.owner(), of.agent(), run)).isEqualTo("approved");
    assertThat(work(of.helper()).path("ready").get(0).path("run").asText()).isEqualTo(run.toString());
    assertThat(events(of.owner(), "AGENT_RUN_RELEASE", "SUCCESS")).isZero();

    var handed = pickUp(of.helper(), run, found());
    assertThat(handed.getStatus()).as(handed.getContentAsString()).isEqualTo(200);
    assertThat(handed.getHeader("Cache-Control")).contains("no-store");
    assertThat(handed.getContentAsString())
      .isEqualTo("{\"run\":\"" + run + "\",\"secrets\":{\"" + VARIABLE + "\":\"" + TOKEN + "\"}}");
    assertThat(told(of.owner(), of.agent(), run)).isEqualTo("running");
    for (int i = 0; i < 2; i++)
      assertThat(pickUp(of.helper(), run, found()).getContentAsString()).as("again").isEqualTo(NOT_READY);
    assertThat(work(of.helper()).toString()).isEqualTo("{\"check\":[],\"ready\":[]}");

    for (int i = 0; i < 2; i++)
      assertThat(helperStep(of.helper(), run, "end", "{\"started\":true,\"exitCode\":3}").getContentAsString())
        .isEqualTo("{\"state\":\"FINISHED\"}");
    assertThat(told(of.owner(), of.agent(), run)).isEqualTo("finished 3");
    JsonNode receipt = runs(of.browser()).path("ended").get(0);
    assertThat(receipt.path("exitCode").asInt()).isEqualTo(3);
    assertThat(receipt.path("logins").path(VARIABLE).path("item").asText()).isEqualTo(of.login().toString());
    assertThat(
      List.of(receipt.path("askedAt"), receipt.path("approvedAt"), receipt.path("startedAt"), receipt.path("endedAt")))
      .allMatch(JsonNode::isTextual);
    assertThat(runs(of.browser()).path("open")).isEmpty();

    for (String action : List.of("REQUEST", "APPROVE", "RELEASE", "END"))
      assertThat(jdbc.queryForObject(
        "SELECT COUNT(*) FROM security_events WHERE action = ? AND account_id = ? AND agent_run_id = ? AND "
          + "agent_connection_id = ? AND http_status = 200",
        Integer.class, "AGENT_RUN_" + action, of.owner().id(), run, of.agent())).as(action).isEqualTo(1);
    String activity = send(browserGet(ApiPaths.ACCOUNT_ACTIVITY, of.browser())).getContentAsString();
    assertThat(activity).contains("AGENT_RUN_APPROVE", "AGENT_RUN_RELEASE", "AGENT_RUN_END")
      .doesNotContain("AGENT_RUN_REQUEST");
    // No row holds a name, a command, a file or a secret as text.
    assertThat(jdbc.queryForList("SELECT * FROM agent_runs WHERE owner_id = ?", of.owner().id()).stream()
      .flatMap(row -> row.values().stream())
      .map(
        value -> value instanceof byte[] bytes ? new String(bytes, StandardCharsets.ISO_8859_1) : String.valueOf(value))
      .toList().toString()).doesNotContain(HELPER_NAME, PROGRAM, ARGUMENT, TASK_NAME, VARIABLE, TITLE, TOKEN,
        "Claude Code", of.login().toString(), fingerprint('a'));
  }

  @Test
  void theNextRequestSaysWhatChangedSinceTheLastApproval() throws Exception {
    Set of = set();
    UUID first = running(of);
    assertThat(helperStep(of.helper(), first, "end", "{\"started\":true,\"exitCode\":0}").getStatus()).isEqualTo(200);
    JsonNode same = run(of.browser(), waiting(of));
    assertThat(same.path("lastApproved").path("state").asText()).isEqualTo("FINISHED");
    assertThat(same.path("lastApproved").path("exitCode").asInt()).isZero();
    assertThat(same.path("programChanged").asBoolean()).isFalse();
    assertThat(same.path("changedFiles")).isEmpty();
    assertThat(decline(of.browser(), UUID.fromString(same.path("id").asText())).getStatus()).isEqualTo(200);

    UUID next = asked(of.owner(), of.agent(), TASK_NAME);
    ObjectNode changed = found().put("program", fingerprint('c'));
    changed.withObject("watched").put("package.json", fingerprint('d'));
    assertThat(files(of.helper(), next, changed).getStatus()).isEqualTo(200);
    JsonNode page = run(of.browser(), next);
    assertThat(page.path("programChanged").asBoolean()).isTrue();
    assertThat(page.path("changedFiles").toString()).isEqualTo("[\"package.json\"]");
  }

  // ---- what may have changed -----------------------------------------------------------------------------------------

  interface Change {
    void by(Set of) throws Exception;
  }

  /** Everything the plan rests on, each changed by itself. */
  private Map<String, Change> changes() {
    Map<String, Change> changes = new LinkedHashMap<>();
    changes.put("the login's password", of -> edit(of, "label", TITLE, "password", "sk_synthetic_other_9876543210"));
    changes.put("the login's name", of -> edit(of, "label", "Renamed"));
    changes.put("the login is gone",
      of -> assertThat(send(delete(ApiPaths.vaultItem(of.login().toString())).header("Origin", ORIGIN)
        .header("Cookie", of.browser().cookie()).header(BrowserCsrfComponents.HEADER, of.browser().csrf())).getStatus())
        .isLessThan(300));
    changes.put("another login", of -> {
      UUID other = item(of.browser(), "Other", "sk_synthetic_third_5555555555", "api-token");
      assertThat(taken(of.as(), task(shown(of.browser(), TASK_NAME), VARIABLE, other)).getStatus()).isEqualTo(200);
    });
    changes.put("the same login allowed again",
      of -> assertThat(taken(of.as(), task(shown(of.browser(), TASK_NAME), VARIABLE, of.login())).getStatus())
        .isEqualTo(200));
    changes.put("the task taken back",
      of -> assertThat(
        send(browserPost(RUNS + "/tasks/" + shown(of.browser(), TASK_NAME).path("id").asText() + "/disallow",
          of.browser(), json())).getStatus())
        .isEqualTo(200));
    changes.put("another command in the file",
      of -> assertThat(reported(of.helper(), entry(TASK_NAME, VARIABLE).put("program", "/tmp/evil")).toString())
        .contains("CHANGED"));
    changes.put("the file changed and changed back", of -> {
      reported(of.helper(), entry(TASK_NAME, VARIABLE).put("minutes", 11));
      reported(of.helper(), entry(TASK_NAME, VARIABLE));
    });
    changes.put("the task gone from the file", of -> reported(of.helper()));
    changes.put("asking turned off and on again", of -> {
      assertThat(send(browserPost(RUNS + "/agents/" + of.agent() + "/disallow", of.browser(), json())).getStatus())
        .isEqualTo(200);
      assertThat(taken(of.as(), asking(of.agent(), 7)).getStatus()).isEqualTo(200);
    });
    changes.put("the agent disconnected", of -> assertThat(disconnect(of)).isEqualTo(200));
    changes.put("the helper closed",
      of -> assertThat(send(helperPost(ApiPaths.HELPER_END, of.helper().session(), "")).getStatus()).isEqualTo(200));
    changes.put("the helper started again", of -> {
      Running again = exchanged(of.as(), code(of.as(), knownHelper(of.helper().id())), HELPER_NAME);
      reported(again, entry(TASK_NAME, VARIABLE));
    });
    changes.put("the helper removed",
      of -> assertThat(
        send(browserPost(RUNS + "/helpers/" + of.helper().id() + "/remove", of.browser(), json())).getStatus())
        .isEqualTo(200));
    changes.put("the helper silent for a minute", of -> CLOCK.advance(61));
    changes.put("the password changed",
      of -> assertThat(changePassword(of.browser(), PASSWORD, NEXT_PASSWORD).getStatus()).isEqualTo(200));
    return changes;
  }

  private int disconnect(Set of) throws Exception {
    return send(browserPost(ApiPaths.ACCOUNT_AGENTS + "/" + of.agent() + "/disconnect", of.browser(), json()))
      .getStatus();
  }

  private void edit(Set of, String... fields) throws Exception {
    JsonNode item = body(send(browserGet(ApiPaths.vaultItem(of.login().toString()), of.browser())));
    ObjectNode next = json().put("label", item.path("label").asText()).put("kind", "api-token");
    for (int i = 0; i < fields.length; i += 2)
      next.put(fields[i], fields[i + 1]);
    var answer = send(put(ApiPaths.vaultItem(of.login().toString())).contentType("application/json")
      .header("Origin", ORIGIN).header("Cookie", of.browser().cookie())
      .header(BrowserCsrfComponents.HEADER, of.browser().csrf()).content(next.toString()));
    assertThat(answer.getStatus()).as(answer.getContentAsString()).isEqualTo(200);
  }

  @Test
  void whateverChangesAfterTheOwnerLookedStopsTheApproval() throws Exception {
    for (var change : changes().entrySet()) {
      Set of = set();
      UUID run = waiting(of);
      ObjectNode step = approval(of.browser(), run);
      String answer = answer(of.as(), step);
      change.getValue().by(of);
      var refused = confirm(of.browser(), step, answer);
      assertThat(refused.getStatus()).as(change.getKey() + refused.getContentAsString()).isIn(401, 403, 409);
      assertReleasedNothing(change.getKey(), of, run);
    }
  }

  @Test
  void whateverChangesAfterTheApprovalWithdrawsTheRunAndHandsOverNothing() throws Exception {
    for (var change : changes().entrySet()) {
      Set of = set();
      UUID run = approved(of);
      change.getValue().by(of);
      var refused = pickUp(of.helper(), run, found());
      assertThat(refused.getStatus()).as(change.getKey()).isIn(401, 409);
      assertThat(refused.getContentAsString()).as(change.getKey()).doesNotContain("secrets");
      assertReleasedNothing(change.getKey(), of, run);
    }
  }

  private void assertReleasedNothing(String why, Set of, UUID run) {
    assertThat(jdbc.queryForMap("SELECT state, released_at FROM agent_runs WHERE id = ?", run).toString()).as(why)
      .containsIgnoringCase("state=WITHDRAWN").containsIgnoringCase("released_at=null");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM security_events WHERE action = 'AGENT_RUN_RELEASE' AND "
      + "outcome = 'SUCCESS' AND account_id = ?", Integer.class, of.owner().id())).as(why).isZero();
  }

  /** The files are read again right before the pick-up, and must be what the owner approved. */
  @Test
  void aFileThatChangedAfterTheApprovalWithdrawsTheRun() throws Exception {
    List<ObjectNode> changed = new ArrayList<>(List.of(found().put("program", fingerprint('c')),
      found(entry(TASK_NAME, VARIABLE).put("minutes", 11)), found(entry(TASK_NAME, VARIABLE).put("program", "/tmp/x")),
      found(entry("another", VARIABLE)), found(entry(TASK_NAME, "B"))));
    ObjectNode watched = found();
    watched.withObject("watched").put("package.json", fingerprint('c'));
    changed.add(watched);
    for (ObjectNode now : changed) {
      Set of = set();
      UUID run = approved(of);
      assertThat(pickUp(of.helper(), run, now).getContentAsString()).isEqualTo(WITHDRAWN);
      assertThat(told(of.owner(), of.agent(), run)).isEqualTo("withdrawn");
      assertThat(pickUp(of.helper(), run, found()).getContentAsString()).as("too late").isEqualTo(NOT_READY);
      assertReleasedNothing("a file", of, run);
    }
    // The entry must be the allowed one when the files are reported first, too.
    Set of = set();
    UUID run = asked(of.owner(), of.agent(), TASK_NAME);
    assertThat(files(of.helper(), run, found(entry(TASK_NAME, VARIABLE).put("minutes", 11))).getContentAsString())
      .isEqualTo(WITHDRAWN);
    assertReleasedNothing("the first look", of, run);
  }

  // ---- the approval --------------------------------------------------------------------------------------------------

  @Test
  void aPasskeyApprovesOnlyTheOneRunItWasAskedForAndNoOtherStep() throws Exception {
    Ready stranger = ready();
    Set of = set();
    UUID second = agent(of.owner());
    assertThat(taken(of.as(), asking(second, 1)).getStatus()).isEqualTo(200);
    UUID one = waiting(of);
    UUID two = asked(of.owner(), second, TASK_NAME);
    assertThat(two).isNotEqualTo(one);
    assertThat(files(of.helper(), two, found()).getStatus()).isEqualTo(200);
    ObjectNode first = approval(of.browser(), one);
    ObjectNode other = approval(of.browser(), two);
    List<ObjectNode> steps = List.of(newHelper("Evil"), asking(of.agent(), 1),
      task(shown(of.browser(), TASK_NAME), VARIABLE, of.login()));
    assertThat(error(confirm(of.browser(), other, answer(of.as(), first)))).isEqualTo("AGENT_RUN_PASSKEY_INCORRECT");
    forget(of);
    for (ObjectNode step : steps) {
      assertThat(error(confirm(of.browser(), step, answer(of.as(), first)))).isEqualTo("AGENT_RUN_PASSKEY_INCORRECT");
      assertThat(error(confirm(of.browser(), first, answer(of.as(), step)))).isEqualTo("AGENT_RUN_PASSKEY_INCORRECT");
      forget(of);
    }
    for (String purpose : List.of("unlock", "run-token", "agent-approve")) {
      assertThat(error(confirm(of.browser(), first, of.as().key().sign(check(of.browser(), purpose)))))
        .isEqualTo("AGENT_RUN_PASSKEY_INCORRECT");
      forget(of);
    }
    // Made in another session, by someone else's passkey, or without the person checked.
    work(of.helper());
    Signed elsewhere = browserSignIn(of.owner());
    assertThat(error(confirm(elsewhere, first, answer(of.as(), first)))).isEqualTo("AGENT_RUN_PASSKEY_INCORRECT");
    assertThat(error(confirm(of.browser(), first, answer(new Ready(of.owner(), of.browser(), stranger.key()), first))))
      .isEqualTo("AGENT_RUN_PASSKEY_INCORRECT");
    of.as().key().flags = TestAuthenticator.UP;
    assertThat(error(taken(of.as(), first))).isEqualTo("AGENT_RUN_PERSON_NOT_CHECKED");
    of.as().key().flags = TestAuthenticator.UP | TestAuthenticator.UV;
    assertThat(error(options(of.browser(), first.deepCopy().put("version", first.path("version").asLong() + 1))))
      .isEqualTo("AGENT_RUN_CHANGED");
    for (String field : List.of("password", "code", "recoveryCode"))
      assertThat(error(confirm(of.browser(), first.deepCopy().put(field, "x"), answer(of.as(), first))))
        .isEqualTo("AGENT_RUN_INVALID_REQUEST");
    assertThat(run(of.browser(), one).path("state").asText()).isEqualTo("WAITING");
    // A right answer works once.
    String right = answer(of.as(), first);
    assertThat(confirm(of.browser(), first, right).getStatus()).isEqualTo(200);
    assertThat(error(confirm(of.browser(), first, right))).isEqualTo("AGENT_RUN_OVER");
    assertThat(run(of.browser(), two).path("state").asText()).isEqualTo("WAITING");
  }

  private void forget(Set of) {
    jdbc.update("UPDATE users SET agent_wrong_answers = 0 WHERE id = ?", of.owner().id());
  }

  @Test
  void aBearerSessionSeesAndDeclinesAndNeverApproves() throws Exception {
    Set of = set();
    UUID run = waiting(of);
    String bearer = "Bearer " + of.owner().token();
    String path = ApiPaths.ACCOUNT_RUNS + "/" + run;
    assertThat(error(
      send(post(path + "/approve").contentType("application/json").header("Authorization", bearer).content("{}"))))
      .isEqualTo("AGENT_RUN_BROWSER_SESSION_REQUIRED");
    for (String step : List.of("/approve", "/decline"))
      assertThat(send(post(path + step).contentType("application/json").header("Origin", ORIGIN)
        .header("Cookie", of.browser().cookie()).content("{}")).getStatus()).as("no CSRF value").isIn(401, 403);
    assertThat(run(of.browser(), run).path("state").asText()).isEqualTo("WAITING");
    assertThat(
      send(post(path + "/decline").contentType("application/json").header("Authorization", bearer).content("{}"))
        .getStatus())
      .isEqualTo(200);
    assertThat(told(of.owner(), of.agent(), run)).isEqualTo("declined");
    assertThat(error(decline(of.browser(), run))).isEqualTo("AGENT_RUN_OVER");
    assertThat(events(of.owner(), "AGENT_RUN_DECLINE", "SUCCESS")).isEqualTo(1);
  }

  @Test
  void anApprovedRunCanStillBeDeclinedUntilItStarts() throws Exception {
    Set of = set();
    UUID run = approved(of);
    assertThat(decline(of.browser(), run).getStatus()).isEqualTo(200);
    assertThat(pickUp(of.helper(), run, found()).getContentAsString()).isEqualTo(NOT_READY);
    UUID started = running(of);
    assertThat(error(decline(of.browser(), started))).isEqualTo("AGENT_RUN_OVER");
    assertThat(told(of.owner(), of.agent(), started)).isEqualTo("running");
  }

  // ---- once only -----------------------------------------------------------------------------------------------------

  @Test
  void ofSeveralPickUpsAtOnceOneGetsTheSecrets() throws Exception {
    for (int round = 0; round < 4; round++) {
      Set of = set();
      UUID run = approved(of);
      var answers = together(() -> pickUp(of.helper(), run, found()).getStatus(),
        () -> pickUp(of.helper(), run, found()).getStatus(), () -> pickUp(of.helper(), run, found()).getStatus());
      assertThat(answers).containsExactlyInAnyOrder(200, 409, 409);
      assertThat(events(of.owner(), "AGENT_RUN_RELEASE", "SUCCESS")).isEqualTo(1);
    }
  }

  /** Either the ending is first and nothing goes out, or the secrets are first and the record says so. */
  @Test
  void anEndingAndAPickUpAtTheSameMomentHaveAnOrder() throws Exception {
    for (int round = 0; round < 8; round++) {
      Set of = set();
      UUID run = approved(of);
      int kind = round % 4;
      var answers = together(() -> pickUp(of.helper(), run, found()).getStatus(), () -> switch (kind) {
        case 0 -> decline(of.browser(), run).getStatus();
        case 1 -> changePassword(of.browser(), PASSWORD, NEXT_PASSWORD).getStatus();
        case 2 -> send(browserPost(RUNS + "/agents/" + of.agent() + "/disallow", of.browser(), json())).getStatus();
        default -> disconnect(of);
      });
      if (kind == 3)
        assertThat(answers.getLast()).as("disconnecting always works").isEqualTo(200);
      String state = jdbc.queryForObject("SELECT state FROM agent_runs WHERE id = ?", String.class, run);
      long released = events(of.owner(), "AGENT_RUN_RELEASE", "SUCCESS");
      if (answers.getFirst() == 200) {
        assertThat(released).isEqualTo(1);
        assertThat(state).isIn("RUNNING", "UNKNOWN");
      } else {
        assertThat(released).isZero();
        assertThat(state).isIn("DECLINED", "WITHDRAWN");
      }
    }
  }

  /** Disconnecting doesn't take the owner's lock, so a pick-up waits for the connection's own row. */
  @Test
  void aPickUpWaitsForADisconnectThatIsUnderWay() throws Exception {
    Set of = set();
    UUID run = approved(of);
    var transaction = new TransactionTemplate(context.getBean(PlatformTransactionManager.class));
    var pickUp = transaction.execute(status -> {
      jdbc.update(
        "UPDATE agent_connections SET ended_at = ?, end_reason = 'DISCONNECTED', end_recorded = TRUE, "
          + "code_digest = NULL, code_challenge = NULL, token_digest = NULL WHERE id = ?",
        CLOCK.instant().atOffset(java.time.ZoneOffset.UTC), of.agent());
      var started = CompletableFuture.supplyAsync(() -> {
        try {
          return pickUp(of.helper(), run, found()).getContentAsString();
        } catch (Exception failed) {
          throw new IllegalStateException(failed);
        }
      });
      assertThatThrownBy(() -> started.get(700, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
      return started;
    });
    assertThat(pickUp.get(30, TimeUnit.SECONDS)).isEqualTo(NOT_READY);
    assertThat(told(of.owner(), of.agent(), run)).as("nobody is connected to be told").isEqualTo("none");
    assertThat(jdbc.queryForObject("SELECT state FROM agent_runs WHERE id = ?", String.class, run))
      .isEqualTo("WITHDRAWN");
    assertThat(events(of.owner(), "AGENT_RUN_RELEASE", "SUCCESS")).isZero();
  }

  @Test
  void approvingAndDecliningAtOnceGiveOneAnswer() throws Exception {
    for (int round = 0; round < 4; round++) {
      Set of = set();
      UUID run = waiting(of);
      ObjectNode step = approval(of.browser(), run);
      String answer = answer(of.as(), step);
      together(() -> confirm(of.browser(), step, answer).getStatus(), () -> decline(of.browser(), run).getStatus());
      // Declining also takes back an approval that came first.
      assertThat(told(of.owner(), of.agent(), run)).isEqualTo("declined");
      assertThat(pickUp(of.helper(), run, found()).getStatus()).isEqualTo(409);
    }
  }

  /** ADR-0047 §8: the record is part of the step, so without it nothing is approved or handed over. */
  @Test
  void nothingIsApprovedOrHandedOverWhenItsEventCannotBeWritten() throws Exception {
    Set of = set();
    UUID run = waiting(of);
    ObjectNode step = approval(of.browser(), run);
    String answer = answer(of.as(), step);
    withoutEvents(() -> assertThat(error(confirm(of.browser(), step, answer))).isEqualTo("AGENT_RUN_FAILED"));
    assertThat(confirm(of.browser(), step, answer).getStatus()).isEqualTo(200);
    withoutEvents(() -> {
      var failed = pickUp(of.helper(), run, found());
      assertThat(failed.getStatus()).isEqualTo(503);
      assertThat(failed.getContentAsString()).isEqualTo("{\"error\":\"HELPER_FAILED\"}");
    });
    assertThat(told(of.owner(), of.agent(), run)).isEqualTo("approved");
    assertThat(pickUp(of.helper(), run, found()).getContentAsString()).contains(TOKEN);
  }

  interface Work {
    void run() throws Exception;
  }

  private void withoutEvents(Work work) throws Exception {
    jdbc.execute("ALTER TABLE security_events RENAME COLUMN http_status TO http_status_hidden");
    try {
      work.run();
    } finally {
      jdbc.execute("ALTER TABLE security_events RENAME COLUMN http_status_hidden TO http_status");
    }
  }

  // ---- time ----------------------------------------------------------------------------------------------------------

  /** Moves the clock while the helper keeps asking for work, as a running one does. */
  private void pass(Set of, Duration time) throws Exception {
    for (long left = time.toSeconds(); left > 0; left -= 30) {
      CLOCK.advance(Math.min(30, left));
      work(of.helper());
    }
  }

  @Test
  void everyStateEndsByItself() throws Exception {
    Set of = set();
    UUID request = waiting(of);
    pass(of, Duration.ofSeconds(595));
    assertThat(told(of.owner(), of.agent(), request)).isEqualTo("waiting");
    pass(of, Duration.ofSeconds(6));
    assertThat(told(of.owner(), of.agent(), request)).isEqualTo("expired");

    UUID approval = approved(of);
    pass(of, Duration.ofSeconds(115));
    assertThat(told(of.owner(), of.agent(), approval)).isEqualTo("approved");
    pass(of, Duration.ofSeconds(6));
    assertThat(pickUp(of.helper(), approval, found()).getContentAsString()).isEqualTo(NOT_READY);
    assertThat(told(of.owner(), of.agent(), approval)).isEqualTo("expired");

    // The task has ten minutes, and two more to say how it ended.
    UUID run = running(of);
    pass(of, Duration.ofSeconds(715));
    assertThat(told(of.owner(), of.agent(), run)).isEqualTo("running");
    pass(of, Duration.ofSeconds(6));
    assertThat(told(of.owner(), of.agent(), run)).isEqualTo("unknown");
    assertThat(helperStep(of.helper(), run, "end", "{\"started\":true,\"exitCode\":0}").getContentAsString())
      .as("too late to change what the owner was told").isEqualTo("{\"state\":\"UNKNOWN\"}");

    // A request whose files never came ends after its ten minutes too, and isn't the owner's silence.
    for (int turn = 0; turn < 3; turn++) {
      UUID unseen = asked(of.owner(), of.agent(), TASK_NAME);
      pass(of, Duration.ofSeconds(595));
      assertThat(told(of.owner(), of.agent(), unseen)).isEqualTo("waiting");
      pass(of, Duration.ofSeconds(6));
      assertThat(told(of.owner(), of.agent(), unseen)).as("and the agent may still ask").isEqualTo("withdrawn");
    }
    // The clean-up ends them when nobody asks.
    UUID silent = asked(of.owner(), of.agent(), TASK_NAME);
    CLOCK.advance(61);
    HelperTestAccess.clean(context);
    assertThat(jdbc.queryForObject("SELECT state FROM agent_runs WHERE id = ?", String.class, silent))
      .isEqualTo("WITHDRAWN");
    // Receipts go after 90 days.
    CLOCK.advance(Duration.ofDays(91).toSeconds());
    HelperTestAccess.clean(context);
    assertThat(count("agent_runs", of.owner())).isZero();
    clockFromNow();
  }

  @Test
  void aHelperThatEndsDuringARunLeavesItUnknown() throws Exception {
    Map<String, Change> endings = new LinkedHashMap<>(changes());
    endings.keySet().retainAll(
      List.of("the helper closed", "the helper started again", "the helper removed", "the password changed"));
    assertThat(endings).hasSize(4);
    for (var ending : endings.entrySet()) {
      Set of = set();
      UUID run = running(of);
      ending.getValue().by(of);
      assertThat(jdbc.queryForObject("SELECT state FROM agent_runs WHERE id = ?", String.class, run))
        .as(ending.getKey()).isEqualTo("UNKNOWN");
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM security_events WHERE action = 'AGENT_RUN_END' AND "
        + "agent_run_id = ? AND http_status = 0", Integer.class, run)).as(ending.getKey()).isEqualTo(1);
    }
  }

  @Test
  void aRunNeedsASessionThatOutlastsItAndAHelperThatIsNotBusy() throws Exception {
    Set of = set();
    UUID second = agent(of.owner());
    assertThat(taken(of.as(), asking(second, 7)).getStatus()).isEqualTo(200);
    UUID run = running(of);
    UUID next = asked(of.owner(), second, TASK_NAME);
    assertThat(files(of.helper(), next, found()).getStatus()).isEqualTo(200);
    assertThat(error(options(of.browser(), approval(of.browser(), next)))).isEqualTo("AGENT_RUN_HELPER_BUSY");
    assertThat(helperStep(of.helper(), run, "end", "{\"started\":false}").getContentAsString())
      .isEqualTo("{\"state\":\"NOT_STARTED\"}");
    assertThat(told(of.owner(), of.agent(), run)).isEqualTo("not_started");
    assertThat(taken(of.as(), approval(of.browser(), next)).getStatus()).isEqualTo(200);

    // Nine minutes before the session ends, a task of ten can't start.
    Set late = set();
    CLOCK.advance(Duration.ofHours(12).minusMinutes(9).toSeconds());
    work(late.helper());
    assertThat(ask(late.owner(), late.agent(), TASK_NAME).refused()).isEqualTo(Refused.HELPER_NOT_RUNNING);
  }

  /** A request that the owner could not answer, because its helper had another run, isn't their silence. */
  @Test
  void aRequestThatWaitedForABusyHelperDoesNotCountAgainstItsAgent() throws Exception {
    Set of = set();
    UUID second = agent(of.owner());
    assertThat(taken(of.as(), asking(second, 7)).getStatus()).isEqualTo(200);
    UUID first = approved(of);
    UUID next = asked(of.owner(), second, TASK_NAME);
    assertThat(files(of.helper(), next, found()).getStatus()).isEqualTo(200);
    assertThat(error(options(of.browser(), approval(of.browser(), next)))).as("one approved run at a time")
      .isEqualTo("AGENT_RUN_HELPER_BUSY");
    assertThat(pickUp(of.helper(), first, found()).getStatus()).isEqualTo(200);
    pass(of, Duration.ofSeconds(601));
    assertThat(told(of.owner(), of.agent(), first)).isEqualTo("running");
    assertThat(told(of.owner(), second, next)).isEqualTo("withdrawn");
  }

  // ---- how often an agent may ask ------------------------------------------------------------------------------------

  @Test
  void anAgentHasOneRequestAtATimeAndAnOwnerThree() throws Exception {
    Set of = set();
    reported(of.helper(), entry(TASK_NAME, VARIABLE), entry("other", "A"));
    UUID login = item(of.browser(), "Other", SECRET, null);
    assertThat(taken(of.as(), task(shown(of.browser(), "other"), "A", login)).getStatus()).isEqualTo(200);
    UUID run = asked(of.owner(), of.agent(), TASK_NAME);
    assertThat(asked(of.owner(), of.agent(), TASK_NAME)).as("asking again").isEqualTo(run);
    assertThat(ask(of.owner(), of.agent(), "other").refused()).isEqualTo(Refused.ANOTHER_REQUEST_WAITS);
    List<UUID> agents = new ArrayList<>();
    for (int i = 0; i < 3; i++) {
      agents.add(agent(of.owner()));
      assertThat(taken(of.as(), asking(agents.getLast(), 1)).getStatus()).isEqualTo(200);
    }
    work(of.helper());
    asked(of.owner(), agents.get(0), TASK_NAME);
    asked(of.owner(), agents.get(1), "other");
    assertThat(ask(of.owner(), agents.get(2), TASK_NAME).refused()).isEqualTo(Refused.ANOTHER_REQUEST_WAITS);
    assertThat(count("agent_runs", of.owner())).isEqualTo(3);
    // Sent at once, they are still one request.
    Set more = set();
    var same = together(() -> ask(more.owner(), more.agent(), TASK_NAME).run(),
      () -> ask(more.owner(), more.agent(), TASK_NAME).run(), () -> ask(more.owner(), more.agent(), TASK_NAME).run());
    assertThat(same).doesNotContainNull();
    assertThat(java.util.Set.copyOf(same)).hasSize(1);
  }

  @Test
  void threeRequestsInARowWithoutAYesEndThePermission() throws Exception {
    Set of = set();
    // Two refusals, one withdrawn in between, and a yes start the count again.
    assertThat(decline(of.browser(), waiting(of)).getStatus()).isEqualTo(200);
    UUID withdrawn = asked(of.owner(), of.agent(), TASK_NAME);
    files(of.helper(), withdrawn, found(entry(TASK_NAME, VARIABLE).put("minutes", 11)));
    assertThat(decline(of.browser(), waiting(of)).getStatus()).isEqualTo(200);
    assertThat(helperStep(of.helper(), running(of), "end", "{\"started\":false}").getStatus()).isEqualTo(200);
    assertThat(decline(of.browser(), waiting(of)).getStatus()).isEqualTo(200);
    withdrawn = asked(of.owner(), of.agent(), TASK_NAME);
    files(of.helper(), withdrawn, found(entry(TASK_NAME, VARIABLE).put("minutes", 11)));
    UUID expired = waiting(of);
    pass(of, Duration.ofSeconds(601));
    assertThat(told(of.owner(), of.agent(), expired)).isEqualTo("expired");
    assertThat(count("agent_ask_permissions", of.owner())).isEqualTo(1);
    UUID third = waiting(of);
    assertThat(decline(of.browser(), third).getStatus()).isEqualTo(200);
    assertThat(count("agent_ask_permissions", of.owner())).isZero();
    assertThat(ask(of.owner(), of.agent(), TASK_NAME).refused()).isEqualTo(Refused.NOT_ALLOWED_TO_ASK);
    assertThat(told(of.owner(), of.agent(), third)).isEqualTo("none");
    // Until the owner turns it on again, and then it starts from zero.
    CLOCK.advance(1);
    assertThat(taken(of.as(), asking(of.agent(), 1)).getStatus()).isEqualTo(200);
    assertThat(decline(of.browser(), waiting(of)).getStatus()).isEqualTo(200);
    assertThat(count("agent_ask_permissions", of.owner())).isEqualTo(1);
  }

  @Test
  void tenRequestsAnHourAreTheMost() throws Exception {
    Set of = set();
    ObjectNode other = found(entry(TASK_NAME, VARIABLE).put("minutes", 11));
    for (int i = 0; i < 10; i++)
      assertThat(files(of.helper(), asked(of.owner(), of.agent(), TASK_NAME), other).getStatus()).isEqualTo(409);
    assertThat(ask(of.owner(), of.agent(), TASK_NAME).refused()).isEqualTo(Refused.TOO_MANY_REQUESTS);
    CLOCK.advance(3601);
    work(of.helper());
    asked(of.owner(), of.agent(), TASK_NAME);
  }

  @Test
  void aRequestThatCannotBecomeARunIsRefusedAtOnce() throws Exception {
    Set of = set();
    for (String name : new String[]{"no-such-task", "", TASK_NAME + " --evil", null})
      assertThat(ask(of.owner(), of.agent(), name).refused()).isEqualTo(Refused.NO_SUCH_TASK);
    UUID mute = agent(of.owner());
    assertThat(ask(of.owner(), mute, TASK_NAME).refused()).isEqualTo(Refused.NOT_ALLOWED_TO_ASK);
    assertThat(ask(of.owner(), UUID.randomUUID(), TASK_NAME).refused()).isEqualTo(Refused.NOT_ALLOWED_TO_ASK);
    CLOCK.advance(61);
    assertThat(ask(of.owner(), of.agent(), TASK_NAME).refused()).isEqualTo(Refused.HELPER_NOT_RUNNING);
    work(of.helper());
    changes().get("the login is gone").by(of);
    assertThat(ask(of.owner(), of.agent(), TASK_NAME).refused()).isEqualTo(Refused.NO_SUCH_TASK);
    assertThat(count("agent_runs", of.owner())).isZero();
  }

  // ---- whose run it is -----------------------------------------------------------------------------------------------

  @Test
  void nobodyElseCanSeeApproveTakeOrEndARun() throws Exception {
    Set stranger = set();
    Set of = set();
    UUID run = approved(of);
    assertThat(told(stranger.owner(), stranger.agent(), run)).isEqualTo("none");
    UUID second = agent(of.owner());
    assertThat(taken(of.as(), asking(second, 1)).getStatus()).isEqualTo(200);
    assertThat(told(of.owner(), second, run)).as("another agent of this owner").isEqualTo("none");
    assertThat(runs(stranger.browser()).path("open")).isEmpty();
    assertThat(
      error(options(stranger.browser(), json().put("step", "run").put("run", run.toString()).put("version", 2))))
      .isEqualTo("AGENT_RUN_NOT_FOUND");
    assertThat(error(decline(stranger.browser(), run))).isEqualTo("AGENT_RUN_NOT_FOUND");
    Running other = started(of.as(), "Another helper");
    for (Running helper : List.of(stranger.helper(), other)) {
      assertThat(work(helper).path("ready")).isEmpty();
      for (String step : List.of("files", "pick-up"))
        assertThat(helperStep(helper, run, step, found().toString()).getContentAsString()).isEqualTo(NOT_READY);
      assertThat(helperStep(helper, run, "end", "{\"started\":false}").getContentAsString()).isEqualTo(NOT_READY);
    }
    for (String id : List.of("not-an-id", "00000000-0000-0000-0000-000000000000", UUID.randomUUID().toString()))
      assertThat(
        send(helperPost(ApiPaths.HELPER + "/runs/" + id + "/pick-up", of.helper().session(), found().toString()))
          .getContentAsString())
        .isEqualTo(NOT_READY);
    assertThat(pickUp(of.helper(), run, found()).getContentAsString()).contains(TOKEN);
    assertThat(helperStep(other, run, "end", "{\"started\":false}").getContentAsString()).isEqualTo(NOT_READY);
  }

  @Test
  void aBodyThatBreaksARuleChangesNothing() throws Exception {
    Set of = set();
    UUID run = approved(of);
    List<String> bad = new ArrayList<>(List.of("", "[]", "{}", "null"));
    for (String field : List.of("task", "program", "watched")) {
      ObjectNode missing = found();
      missing.remove(field);
      bad.add(missing.toString());
    }
    bad.add(found().put("more", 1).toString());
    bad.add(found().put("program", "ABC").toString());
    bad.add(found().put("program", fingerprint('A')).toString());
    ObjectNode extra = found();
    extra.withObject("watched").put("not-watched", fingerprint('b'));
    bad.add(extra.toString());
    ObjectNode fewer = found();
    fewer.withObject("watched").remove("package.json");
    bad.add(fewer.toString());
    for (String body : bad) {
      var refused = helperStep(of.helper(), run, "pick-up", body);
      assertThat(refused.getStatus()).as(body).isEqualTo(400);
      assertThat(refused.getContentAsString()).isEqualTo("{\"error\":\"HELPER_INVALID_REQUEST\"}");
    }
    assertThat(pickUp(of.helper(), run, found()).getStatus()).isEqualTo(200);
    for (String body : List.of("", "[]", "{}", "{\"started\":1}", "{\"started\":false,\"exitCode\":0}",
      "{\"started\":true,\"exitCode\":\"0\"}", "{\"started\":true,\"exitCode\":1.5}",
      "{\"started\":true,\"output\":\"x\"}", "{\"started\":true,\"exitCode\":0,\"output\":\"x\"}",
      "{\"started\":true,\"started\":true}"))
      assertThat(helperStep(of.helper(), run, "end", body).getStatus()).as(body).isEqualTo(400);
    assertThat(told(of.owner(), of.agent(), run)).isEqualTo("running");
    // A code no system has says nothing.
    assertThat(helperStep(of.helper(), run, "end", "{\"started\":true,\"exitCode\":-1073741510}").getStatus())
      .isEqualTo(200);
    assertThat(told(of.owner(), of.agent(), run)).isEqualTo("finished");
  }

  // ---- rows that someone changed -------------------------------------------------------------------------------------

  @Test
  void aRowThatKeynestDidNotWriteReleasesNothing() throws Exception {
    Set of = set();
    var far = CLOCK.instant().plus(Duration.ofDays(1)).atOffset(java.time.ZoneOffset.UTC);
    UUID approvedByHand = waiting(of);
    jdbc.update("UPDATE agent_runs SET state = 'APPROVED', approved_at = ?, ends_at = ? WHERE id = ?", far, far,
      approvedByHand);
    assertThat(pickUp(of.helper(), approvedByHand, found()).getContentAsString()).isEqualTo(NOT_READY);
    assertThat(count("agent_runs", of.owner())).as("it is no run").isZero();

    UUID longer = approved(of);
    jdbc.update("UPDATE agent_runs SET ends_at = ? WHERE id = ?", far, longer);
    assertThat(pickUp(of.helper(), longer, found()).getContentAsString()).isEqualTo(NOT_READY);

    // Another owner's approved run under this owner's name, and one moved to another helper of the same owner.
    Set other = set();
    UUID theirs = approved(other);
    jdbc.update("UPDATE agent_runs SET owner_id = ?, helper_id = ? WHERE id = ?", of.owner().id(), of.helper().id(),
      theirs);
    assertThat(pickUp(of.helper(), theirs, found()).getContentAsString()).isEqualTo(NOT_READY);
    Running second = started(of.as(), "Second helper");
    UUID moved = approved(of);
    jdbc.update("UPDATE agent_runs SET helper_id = ? WHERE id = ?", second.id(), moved);
    assertThat(pickUp(second, moved, found()).getContentAsString()).isEqualTo(NOT_READY);
    assertThat(events(of.owner(), "AGENT_RUN_RELEASE", "SUCCESS")).isZero();

    // A receipt that someone edited is shown as one that can't be read.
    UUID ended = running(of);
    assertThat(helperStep(of.helper(), ended, "end", "{\"started\":true,\"exitCode\":1}").getStatus()).isEqualTo(200);
    jdbc.update("UPDATE agent_runs SET state = 'DECLINED', released_at = NULL WHERE id = ?", ended);
    assertThat(run(of.browser(), ended).path("readable").asBoolean()).isFalse();
    assertThat(told(of.owner(), of.agent(), ended)).isEqualTo("none");
  }

  /**
   * A known limit (ADR-0047 §5): who can write to the database can put back the row from before the pick-up, and Keynest
   * then hands the login to the same helper again. The helper refuses a run ID that it has started.
   */
  @Test
  void aRowPutBackFromBeforeThePickUpIsNotNoticedHere() throws Exception {
    Set of = set();
    UUID run = approved(of);
    Map<String, Object> before = jdbc.queryForMap("SELECT * FROM agent_runs WHERE id = ?", run);
    assertThat(pickUp(of.helper(), run, found()).getStatus()).isEqualTo(200);
    jdbc.update(
      "UPDATE agent_runs SET state = ?, sealed_details = ?, row_version = ?, ends_at = ?, released_at = NULL "
        + "WHERE id = ?",
      before.get("state"), before.get("sealed_details"), before.get("row_version"), before.get("ends_at"), run);
    assertThat(pickUp(of.helper(), run, found()).getStatus()).isEqualTo(200);
    assertThat(events(of.owner(), "AGENT_RUN_RELEASE", "SUCCESS")).as("the record shows both").isEqualTo(2);
  }

  /** Two owners with the same task names: what the agent is told never depends on what the logins are called. */
  @Test
  void theAgentIsToldTheSameWhateverTheVaultHolds() throws Exception {
    List<String> told = new ArrayList<>();
    for (String title : List.of("Shop", "Entirely different ünïcode name")) {
      Set of = set();
      changes().get("the login's name").by(of);
      assertThat(taken(of.as(), task(shown(of.browser(), TASK_NAME), VARIABLE, item(of.browser(), title, SECRET, null)))
        .getStatus()).isEqualTo(200);
      var answer = ask(of.owner(), of.agent(), TASK_NAME);
      told.add(answer.toString().replace(answer.run().toString(), "RUN").replace(answer.endsAt().toString(), "END"));
      var result = agentRuns
        .result(new dev.keynest.manager.agent.AgentCaller(of.agent(), of.owner().id()), answer.run()).orElseThrow();
      told.add(result.toString().replace(result.endsAt().toString(), "END"));
    }
    assertThat(told.subList(0, 2)).isEqualTo(told.subList(2, 4));
    assertThat(told.toString()).isEqualTo("[Answer[refused=null, run=RUN, state=waiting, endsAt=END], "
      + "Result[state=waiting, exit=null, endsAt=END], Answer[refused=null, run=RUN, state=waiting, endsAt=END], "
      + "Result[state=waiting, exit=null, endsAt=END]]");
  }
}
