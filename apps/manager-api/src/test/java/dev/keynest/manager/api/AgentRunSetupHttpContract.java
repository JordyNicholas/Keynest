package dev.keynest.manager.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.keynest.manager.auth.secondfactor.TestAuthenticator;
import dev.keynest.manager.helper.HelperTestAccess;
import dev.keynest.manager.http.ApiPaths;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.http.HttpMethod;
import org.springframework.mock.web.MockHttpServletResponse;

/**
 * ADR-0047 build step 1 over HTTP, on H2 and PostgreSQL: a helper is started, a task allowed and an agent let ask, each
 * with a passkey made for exactly that, and everything that refuses or ends one of them. {@code AgentRunLoggingTest} runs
 * every case again and looks for what is private in the log and in the stored rows and events.
 */
@SpringBootTest(properties = {"keynest.rate-limit.enabled=false", "keynest.second-factor.setup-enabled=true",
  "keynest.login-throttle.failure-limit=50", "keynest.browser-session.enabled=true",
  "keynest.browser-session.origin=https://keynest.example", "keynest.browser-session.lifetime=7d",
  "keynest.browser-session.idle-timeout=8h", "keynest.run-tokens.enabled=true", "keynest.agent-tools.enabled=true",
  "keynest.agent-runs.enabled=true", "keynest.agent-runs.unreviewed=made-up-logins-only"})
@AutoConfigureMockMvc
abstract class AgentRunSetupHttpContract extends AgentRunHttpSupport {
  private static final String OTHER = "mN7&pQ8*rS9!tU2@vW3#";
  private static final String NEXT_PASSWORD = "Another synthetic passphrase!43";

  @Autowired
  RouteAccessCatalog catalog;
  @Autowired
  ApplicationContext context;

  // ---- the whole way -------------------------------------------------------------------------------------------------

  @Test
  void aHelperIsStartedItsTaskAllowedAndAnAgentLetAskAndEachIsTakenBack() throws Exception {
    Ready as = ready();
    Signed browser = as.browser();
    UUID agent = agent(as.owner());
    JsonNode empty = list(browser);
    assertThat(empty.path("unreviewed").asText()).isEqualTo("made-up-logins-only");
    assertThat(empty.path("helpers")).isEmpty();
    assertThat(empty.path("agents").get(0).path("mayAskUntil").isNull()).isTrue();

    String code = code(as, newHelper(HELPER_NAME));
    assertThat(list(browser).path("helpers").get(0).path("state").asText()).isEqualTo("WAITING_FOR_CODE");
    Running helper = exchanged(as, code, HELPER_NAME);
    JsonNode running = list(browser).path("helpers").get(0);
    assertThat(running.path("state").asText()).isEqualTo("STARTED");
    assertThat(Duration.between(CLOCK.instant(), Instant.parse(running.path("expiresAt").asText())))
      .isBetween(Duration.ofHours(12).minusSeconds(5), Duration.ofHours(12));
    assertThat(events(as.owner(), "AGENT_HELPER_START", "SUCCESS")).isEqualTo(1);

    JsonNode states = reported(helper, entry(TASK_NAME, VARIABLE, "API_TOKEN"), entry("smoke-test", VARIABLE));
    assertThat(states.toString()).isEqualTo("{\"" + TASK_NAME + "\":\"NEW\",\"smoke-test\":\"NEW\"}");
    JsonNode task = shown(browser, TASK_NAME);
    assertThat(task.path("program").asText()).isEqualTo(PROGRAM);
    assertThat(task.path("arguments").toString()).isEqualTo("[\"deploy.mjs\",\"" + ARGUMENT + "\"]");
    assertThat(task.path("folder").asText()).isEqualTo("/home/canary-4f1c/website");
    assertThat(task.path("watch")).hasSize(2);
    assertThat(task.path("minutes").asInt()).isEqualTo(10);

    UUID login = item(browser, "Website", SECRET, null);
    UUID token = item(browser, "Host", "sk_synthetic_0123456789", "api-token");
    var allowed = taken(as, task(task, VARIABLE, login, "API_TOKEN", token));
    assertThat(allowed.getStatus()).as(allowed.getContentAsString()).isEqualTo(200);
    JsonNode after = shown(browser, TASK_NAME);
    assertThat(after.path("state").asText()).isEqualTo("ALLOWED");
    assertThat(after.path("allowedAt").asText()).isEqualTo(body(allowed).path("allowedAt").asText());
    assertThat(after.path("logins").path(VARIABLE).asText()).isEqualTo(login.toString());
    assertThat(after.path("logins").path("API_TOKEN").asText()).isEqualTo(token.toString());
    // The same file reported again changes nothing.
    assertThat(reported(helper, entry(TASK_NAME, VARIABLE, "API_TOKEN"), entry("smoke-test", VARIABLE)).toString())
      .isEqualTo("{\"" + TASK_NAME + "\":\"ALLOWED\",\"smoke-test\":\"NEW\"}");
    assertThat(events(as.owner(), "AGENT_TASK_ALLOW", "SUCCESS")).isEqualTo(1);

    var asks = taken(as, asking(agent, 1));
    assertThat(asks.getStatus()).as(asks.getContentAsString()).isEqualTo(200);
    String until = body(asks).path("mayAskUntil").asText();
    assertThat(Duration.between(CLOCK.instant(), Instant.parse(until))).isBetween(Duration.ofDays(1).minusSeconds(5),
      Duration.ofDays(1));
    assertThat(list(browser).path("agents").get(0).path("mayAskUntil").asText()).isEqualTo(until);
    assertThat(events(as.owner(), "AGENT_ASK_ALLOW", "SUCCESS")).isEqualTo(1);

    // No row holds the code, the session, a name, a command or a login's item as text.
    for (String table : List.of("agent_helpers", "agent_helper_sessions", "agent_tasks", "agent_ask_permissions"))
      assertThat(jdbc.queryForList("SELECT * FROM " + table + " WHERE owner_id = ?", as.owner().id()).stream()
        .flatMap(row -> row.values().stream())
        .map(value -> value instanceof byte[] bytes
          ? new String(bytes, java.nio.charset.StandardCharsets.ISO_8859_1)
          : String.valueOf(value))
        .toList().toString()).doesNotContain(code, helper.session(), HELPER_NAME, PROGRAM, ARGUMENT, TASK_NAME,
          VARIABLE, login.toString(), token.toString());

    // Each is taken back without a passkey, and once.
    for (String path : List.of("/agents/" + agent + "/disallow", "/tasks/" + after.path("id").asText() + "/disallow"))
      assertThat(send(browserPost(RUNS + path, browser, json())).getStatus()).isEqualTo(200);
    assertThat(send(browserPost(RUNS + "/agents/" + agent + "/disallow", browser, json())).getStatus()).isEqualTo(404);
    assertThat(list(browser).path("agents").get(0).path("mayAskUntil").isNull()).isTrue();
    JsonNode back = shown(browser, TASK_NAME);
    assertThat(back.path("state").asText()).isEqualTo("NEW");
    assertThat(back.path("logins")).isEmpty();
    assertThat(send(helperPost(ApiPaths.HELPER_END, helper.session(), "")).getStatus()).isEqualTo(200);
    assertThat(works(helper)).isFalse();
    assertThat(events(as.owner(), "AGENT_HELPER_END", "SUCCESS")).isEqualTo(1);
    assertThat(list(browser).path("helpers").get(0).path("state").asText()).isEqualTo("STOPPED");
    String remove = RUNS + "/helpers/" + helper.id() + "/remove";
    assertThat(send(browserPost(remove, browser, json())).getStatus()).isEqualTo(200);
    assertThat(send(browserPost(remove, browser, json())).getStatus()).isEqualTo(404);
    assertThat(List.of(count("agent_helpers", as.owner()), count("agent_tasks", as.owner()))).containsOnly(0);
    String activity = send(browserGet(ApiPaths.ACCOUNT_ACTIVITY, browser)).getContentAsString();
    assertThat(activity).contains("AGENT_HELPER_START", "AGENT_HELPER_END", "AGENT_TASK_ALLOW", "AGENT_ASK_ALLOW");
  }

  // ---- start codes and sessions --------------------------------------------------------------------------------------

  @Test
  void aStartCodeWorksOnceForFiveMinutesAndEveryOtherGetsTheSameAnswer() throws Exception {
    Ready as = ready();
    String used = code(as, newHelper("One"));
    Running first = exchanged(as, used, "One");
    String replaced = code(as, newHelper("Two"));
    UUID two = UUID.fromString(list(as.browser()).path("helpers").get(1).path("id").asText());
    String late = code(as, knownHelper(two));
    CLOCK.advance(301);
    List<MockHttpServletResponse> refused = new ArrayList<>();
    for (String code : List.of(used, replaced, late, "keynest_start_" + "A".repeat(43), "keynest_start_short",
      first.session(), ""))
      refused.add(send(exchange(code)));
    assertThat(refused).extracting(MockHttpServletResponse::getStatus).containsOnly(401);
    assertThat(refused).extracting(MockHttpServletResponse::getContentAsString)
      .containsOnly("{\"error\":\"HELPER_CODE_REFUSED\"}");
    // A start code is no session either.
    String fresh = code(as, knownHelper(two));
    assertThat(works(new Running(two, fresh))).isFalse();
    assertThat(send(exchange(fresh)).getStatus()).isEqualTo(200);
    for (String bad : List.of("", "[]", "{\"code\":1}", "{\"code\":\"a\",\"password\":\"b\"}",
      "{\"code\":\"" + "a".repeat(200) + "\"}"))
      assertThat(send(post(ApiPaths.HELPER_SESSION).contentType("application/json").content(bad)).getStatus())
        .isEqualTo(400);
    assertThat(
      send(post(ApiPaths.HELPER_SESSION).contentType("application/json").content(" ".repeat(1025))).getStatus())
      .isEqualTo(413);
  }

  @Test
  void twoUsesOfOneCodeAtOnceGiveOneSession() throws Exception {
    Ready as = ready();
    String code = code(as, newHelper("One"));
    var answers = together(() -> send(exchange(code)).getStatus(), () -> send(exchange(code)).getStatus(),
      () -> send(exchange(code)).getStatus());
    assertThat(answers).containsExactlyInAnyOrder(200, 401, 401);
    assertThat(count("agent_helper_sessions", as.owner())).isEqualTo(1);
  }

  @Test
  void startingAgainEndsTheSessionAndASessionEndsAfterTwelveHours() throws Exception {
    Ready as = ready();
    Running first = started(as, "One");
    assertThat(works(first)).isTrue();
    // Asking for the options ends nothing: only the passkey does.
    assertThat(options(as.browser(), knownHelper(first.id())).getStatus()).isEqualTo(200);
    assertThat(works(first)).isTrue();
    String code = code(as, knownHelper(first.id()));
    assertThat(works(first)).isFalse();
    Running second = exchanged(as, code, "One");
    assertThat(second.id()).isEqualTo(first.id());
    assertThat(works(second)).isTrue();
    CLOCK.advance(Duration.ofHours(12).toSeconds() - 60);
    assertThat(works(second)).isTrue();
    CLOCK.advance(61);
    assertThat(works(second)).isFalse();
    assertThat(list(browserSignIn(as.owner())).path("helpers").get(0).path("state").asText()).isEqualTo("STOPPED");
    HelperTestAccess.clean(context);
    assertThat(count("agent_helper_sessions", as.owner())).isZero();
    assertThat(events(as.owner(), "AGENT_HELPER_END", "SUCCESS")).isEqualTo(2);
  }

  @Test
  void anOwnerHasThreeHelpersWithNamesOfTheirOwn() throws Exception {
    Ready as = ready();
    started(as, "One");
    started(as, "Two");
    assertThat(error(options(as.browser(), newHelper(" one ")))).isEqualTo("AGENT_RUN_NAME_TAKEN");
    // Two challenges for the last place, in two sessions: the second start finds it taken.
    var other = new Ready(as.owner(), browserSignIn(as.owner()), as.key());
    String third = answer(as, newHelper("Three"));
    String fourth = answer(other, newHelper("Four"));
    assertThat(confirm(as.browser(), newHelper("Three"), third).getStatus()).isEqualTo(200);
    assertThat(error(confirm(other.browser(), newHelper("Four"), fourth))).isEqualTo("AGENT_RUN_TOO_MANY_HELPERS");
    assertThat(wrongAnswers(as.owner())).isZero();
    assertThat(count("agent_helpers", as.owner())).isEqualTo(3);
    for (String bad : List.of("", " ", "a".repeat(41), "a\u202eb", "a\u200bb", "a\u0000b", "a\u00a0b", "a\u3164"))
      assertThat(error(options(as.browser(), newHelper(bad)))).as(bad).isEqualTo("AGENT_RUN_INVALID_REQUEST");
  }

  // ---- what a passkey confirms ---------------------------------------------------------------------------------------

  @Test
  void aChallengeConfirmsOnlyTheExactThingItWasMadeFor() throws Exception {
    Ready as = ready();
    Running helper = started(as, "One");
    reported(helper, entry("deploy", "A"), entry("other", "A"));
    JsonNode deploy = shown(as.browser(), "deploy");
    JsonNode other = shown(as.browser(), "other");
    UUID one = item(as.browser(), "One", SECRET, null);
    UUID two = item(as.browser(), "Two", OTHER, null);
    UUID agent = agent(as.owner());
    UUID second = agent(as.owner());
    ObjectNode allow = task(deploy, "A", one);
    ObjectNode ask = asking(agent, 1);
    record Swap(ObjectNode asked, ObjectNode confirmed) {
    }
    // Another name, helper, login, task, number of days or agent, and then every step in place of every other.
    List<Swap> swaps = new ArrayList<>(List.of(new Swap(newHelper("Good"), newHelper("Evil")),
      new Swap(newHelper("One more"), knownHelper(helper.id())), new Swap(allow, task(deploy, "A", two)),
      new Swap(allow, task(other, "A", one)), new Swap(ask, asking(agent, 7)), new Swap(ask, asking(second, 1))));
    List<ObjectNode> steps = List.of(newHelper("Good"), allow, ask);
    for (ObjectNode asked : steps)
      for (ObjectNode confirmed : steps)
        if (asked != confirmed)
          swaps.add(new Swap(asked, confirmed));
    for (Swap swap : swaps) {
      assertThat(error(confirm(as.browser(), swap.confirmed(), answer(as, swap.asked()))))
        .isEqualTo("AGENT_RUN_PASSKEY_INCORRECT");
      // It counted as wrong. Start from zero again for the next one.
      assertThat(wrongAnswers(as.owner())).isEqualTo(1);
      forgetWrongAnswers(as.owner());
    }
    // Nor does a challenge for an ordinary step, whichever it is.
    for (String purpose : List.of("unlock", "add", "required", "recovery-codes", "disable", "ai-key-save", "ai-key-use",
      "run-token", "agent-approve"))
      for (ObjectNode step : steps) {
        assertThat(error(confirm(as.browser(), step, as.key().sign(check(as.browser(), purpose))))).as(purpose)
          .isEqualTo("AGENT_RUN_PASSKEY_INCORRECT");
        forgetWrongAnswers(as.owner());
      }
    // And a challenge for one of these confirms no ordinary step.
    for (ObjectNode step : steps) {
      assertThat(send(browserPost(ApiPaths.ACCOUNT_PASSKEYS_REQUIRED, as.browser(),
        json().put("required", true).put("password", PASSWORD).put("passkey", answer(as, step)))).getStatus())
        .isEqualTo(403);
      assertThat(error(make(as.browser(), wanted("A", one).put("name", "Deploy").put("passkey", answer(as, step)))))
        .isEqualTo("RUN_TOKEN_PASSKEY_INCORRECT");
    }
    // The names of the new steps can't be asked for where a step is only named.
    for (String purpose : List.of("agent-helper", "agent-task", "agent-ask", "AGENT_HELPER"))
      assertThat(send(control(post(ApiPaths.BROWSER_PASSKEY_CHECK)).header("Cookie", as.browser().cookie())
        .header(BrowserCsrfComponents.HEADER, as.browser().csrf()).content(json().put("purpose", purpose).toString()))
        .getStatus()).isEqualTo(400);
    assertThat(list(as.browser()).path("helpers")).hasSize(1);
    assertThat(shown(as.browser(), "deploy").path("state").asText()).isEqualTo("NEW");
    assertThat(count("agent_ask_permissions", as.owner())).isZero();
  }

  private void forgetWrongAnswers(Owner owner) {
    jdbc.update("UPDATE users SET agent_wrong_answers = 0 WHERE id = ?", owner.id());
  }

  @Test
  void oneAnswerSentTwiceAtOnceTakesTheStepOnce() throws Exception {
    Ready as = ready();
    for (int round = 0; round < 4; round++) {
      String name = "Round " + round;
      ObjectNode step = round == 0 ? newHelper(name) : knownHelper(helperId(as));
      String answer = answer(as, step);
      var statuses = together(() -> confirm(as.browser(), step, answer).getStatus(),
        () -> confirm(as.browser(), step, answer).getStatus());
      // The other finds the name taken or the challenge spent.
      assertThat(statuses).containsOnlyOnce(200).allMatch(status -> List.of(200, 403, 409).contains(status));
      forgetWrongAnswers(as.owner());
    }
    assertThat(count("agent_helpers", as.owner())).isEqualTo(1);
  }

  private UUID helperId(Ready as) throws Exception {
    return UUID.fromString(list(as.browser()).path("helpers").get(0).path("id").asText());
  }

  @Test
  void anAnswerWorksOnceInItsOwnSessionInTimeAndFromTheOwnersOwnPasskey() throws Exception {
    Ready as = ready();
    UUID agent = agent(as.owner());
    String once = answer(as, asking(agent, 1));
    assertThat(confirm(as.browser(), asking(agent, 1), once).getStatus()).isEqualTo(200);
    assertThat(error(confirm(as.browser(), asking(agent, 1), once))).isEqualTo("AGENT_RUN_PASSKEY_INCORRECT");

    String elsewhere = answer(as, asking(agent, 1));
    Signed another = browserSignIn(as.owner());
    assertThat(error(confirm(another, asking(agent, 1), elsewhere))).isEqualTo("AGENT_RUN_PASSKEY_INCORRECT");

    Ready stranger = ready();
    var foreign = new Ready(as.owner(), as.browser(), stranger.key());
    assertThat(error(confirm(as.browser(), asking(agent, 1), answer(foreign, asking(agent, 1)))))
      .isEqualTo("AGENT_RUN_PASSKEY_INCORRECT");
    assertThat(error(confirm(as.browser(), asking(agent, 1), "{}"))).isEqualTo("AGENT_RUN_PASSKEY_INCORRECT");

    String late = answer(as, asking(agent, 1));
    CLOCK.advance(301);
    assertThat(error(confirm(as.browser(), asking(agent, 1), late))).isEqualTo("AGENT_RUN_PASSKEY_INCORRECT");
    assertThat(events(as.owner(), "AGENT_ASK_ALLOW", "REJECTED")).isPositive();
  }

  @Test
  void aPasskeyWithoutAFingerprintAFaceOrAPinTakesNoStepAndIsNoWrongAnswer() throws Exception {
    Ready as = ready();
    UUID agent = agent(as.owner());
    as.key().flags = TestAuthenticator.UP;
    for (int i = 0; i < 6; i++)
      assertThat(error(taken(as, asking(agent, 1)))).isEqualTo("AGENT_RUN_PERSON_NOT_CHECKED");
    assertThat(wrongAnswers(as.owner())).isZero();
    assertThat(count("agent_ask_permissions", as.owner())).isZero();
    as.key().flags = TestAuthenticator.UP | TestAuthenticator.UV;
    assertThat(taken(as, asking(agent, 1)).getStatus()).isEqualTo(200);
  }

  @Test
  void fiveWrongAnswersCloseEveryStepUntilTheNextBrowserSignIn() throws Exception {
    Ready as = ready();
    UUID agent = agent(as.owner());
    String ready = answer(as, asking(agent, 1));
    // Sent together, they share the same five.
    var wrong = together(() -> error(confirm(as.browser(), asking(agent, 1), "{}")),
      () -> error(confirm(as.browser(), asking(agent, 1), "{}")),
      () -> error(confirm(as.browser(), newHelper("One"), "{}")),
      () -> error(confirm(as.browser(), newHelper("One"), "{}")),
      () -> error(confirm(as.browser(), newHelper("One"), "{}")),
      () -> error(confirm(as.browser(), newHelper("One"), "{}")));
    assertThat(wrong.stream().filter("AGENT_RUN_PASSKEY_INCORRECT"::equals)).hasSize(5);
    assertThat(wrong).contains("AGENT_RUN_CLOSED");
    assertThat(error(confirm(as.browser(), asking(agent, 1), ready))).isEqualTo("AGENT_RUN_CLOSED");
    assertThat(wrongAnswers(as.owner())).isEqualTo(5);
    // Approving an agent is closed with them: it is one count.
    String query = "response_type=code&client_id=https%3A%2F%2Fclaude.ai%2Foauth%2Fclaude-code-client-metadata"
      + "&redirect_uri=http%3A%2F%2Flocalhost%3A51763%2Fcallback&code_challenge=" + "A".repeat(43)
      + "&code_challenge_method=S256&state=s&scope=keynest%3Apublic-rules"
      + "&resource=https%3A%2F%2Fkeynest.example%2Fapi%2Fv1%2Fmcp";
    var approval = send(browserPost(ApiPaths.ACCOUNT_AGENTS_APPROVE, as.browser(),
      json().put("query", query).put("days", "7").put("password", PASSWORD).put("code", nextCode(as.owner()))));
    assertThat(error(approval)).isEqualTo("AGENT_APPROVAL_CLOSED");
    Signed again = browserSignIn(as.owner());
    assertThat(wrongAnswers(as.owner())).isZero();
    assertThat(taken(new Ready(as.owner(), again, as.key()), asking(agent, 1)).getStatus()).isEqualTo(200);
  }

  @Test
  void nothingButAPasskeyIsTakenAndAnythingElseIsRefusedByName() throws Exception {
    Ready as = ready();
    UUID agent = agent(as.owner());
    for (String field : List.of("password", "code", "recoveryCode", "anything")) {
      var refused = confirm(as.browser(), asking(agent, 1).put(field, "x"), answer(as, asking(agent, 1)));
      assertThat(error(refused)).as(field).isEqualTo("AGENT_RUN_INVALID_REQUEST");
      assertThat(error(options(as.browser(), asking(agent, 1).put(field, "x")))).isEqualTo("AGENT_RUN_INVALID_REQUEST");
    }
    String path = RUNS + "/agents/" + agent + "/allow";
    for (ObjectNode body : List.of(json(), json().put("days", 1), json().put("days", 1).put("passkey", ""),
      json().put("days", 2).put("passkey", "{}"), json().put("days", "1").put("passkey", "{}"),
      json().put("days", 1.5).put("passkey", "{}")))
      assertThat(error(send(browserPost(path, as.browser(), body)))).as(body.toString())
        .isEqualTo("AGENT_RUN_INVALID_REQUEST");
    for (String body : List.of("", "[]", "null", "{\"step\":\"agent\"", "{\"step\":\"agent\",\"step\":\"agent\"}",
      "{\"step\":\"run\"}", "{}"))
      assertThat(error(send(post(ApiPaths.ACCOUNT_AGENT_RUNS_OPTIONS).contentType("application/json")
        .header("Origin", ORIGIN).header("Cookie", as.browser().cookie())
        .header(BrowserCsrfComponents.HEADER, as.browser().csrf()).content(body)))).as(body)
        .isEqualTo("AGENT_RUN_INVALID_REQUEST");
    var large = send(browserPost(path, as.browser(), json().put("passkey", "x".repeat(AgentRunRequest.MAX_BYTES))));
    assertThat(large.getStatus()).isIn(400, 413);
    assertThat(wrongAnswers(as.owner())).isZero();
    assertThat(count("agent_ask_permissions", as.owner())).isZero();

    // Without a passkey there is no step to take, and two-step sign-in alone is not enough.
    Owner plain = owner();
    assertThat(error(options(browserSignInPasswordOnly(plain.email()), newHelper("One"))))
      .isEqualTo("AGENT_RUN_PASSKEY_NEEDED");
    Owner codes = enabledOwner();
    Signed browser = browserSignIn(codes);
    assertThat(error(options(browser, newHelper("One")))).isEqualTo("AGENT_RUN_PASSKEY_NEEDED");
    assertThat(list(browser).path("helpers")).isEmpty();
  }

  // ---- tasks ---------------------------------------------------------------------------------------------------------

  @Test
  void anyChangeToAnEntryMakesItWaitToBeAllowedAgain() throws Exception {
    Ready as = ready();
    Running helper = started(as, "One");
    UUID login = item(as.browser(), "One", SECRET, null);
    List<UnaryOperator<ObjectNode>> changes = List.of(entry -> entry.put("program", "/usr/bin/env"), entry -> {
      entry.withArray("arguments").add("--more");
      return entry;
    }, entry -> {
      entry.putArray("arguments").add(ARGUMENT).add("deploy.mjs");
      return entry;
    }, entry -> entry.put("folder", "/tmp"), entry -> {
      entry.putArray("watch").add("package.json");
      return entry;
    }, entry -> entry.put("minutes", 11), entry -> {
      entry.putArray("secrets").add("B");
      return entry;
    });
    for (UnaryOperator<ObjectNode> change : changes) {
      reported(helper, entry("deploy", "A"));
      JsonNode task = shown(as.browser(), "deploy");
      assertThat(taken(as, task(task, "A", login)).getStatus()).isEqualTo(200);
      ObjectNode changed = change.apply(entry("deploy", "A"));
      assertThat(reported(helper, changed).path("deploy").asText()).isEqualTo("CHANGED");
      // Changing it back doesn't bring back what was allowed.
      assertThat(reported(helper, entry("deploy", "A")).path("deploy").asText()).isEqualTo("CHANGED");
      JsonNode now = shown(as.browser(), "deploy");
      assertThat(now.path("logins")).isEmpty();
      assertThat(now.path("allowedAt").isNull()).isTrue();
    }
    // One that isn't in the file any more goes, and is a new one when it comes back.
    JsonNode last = shown(as.browser(), "deploy");
    assertThat(taken(as, task(last, "A", login)).getStatus()).isEqualTo(200);
    assertThat(reported(helper)).isEmpty();
    assertThat(list(as.browser()).path("tasks")).isEmpty();
    assertThat(reported(helper, entry("deploy", "A")).path("deploy").asText()).isEqualTo("NEW");
    assertThat(error(options(as.browser(), task(last, "A", login)))).isEqualTo("AGENT_RUN_NOT_FOUND");
  }

  /** The hostile case: the file changes between what the owner was shown and their fingerprint. */
  @Test
  void aTaskThatChangesWhileTheOwnerLooksIsNotAllowed() throws Exception {
    Ready as = ready();
    Running helper = started(as, "One");
    UUID login = item(as.browser(), "One", SECRET, null);
    reported(helper, entry("deploy", "A"));
    JsonNode seen = shown(as.browser(), "deploy");
    String answer = answer(as, task(seen, "A", login));
    reported(helper, entry("deploy", "A").put("program", "/tmp/evil"));
    assertThat(error(confirm(as.browser(), task(seen, "A", login), answer))).isEqualTo("AGENT_RUN_TASK_CHANGED");
    // Naming the new version doesn't help: the challenge was for the old entry.
    JsonNode now = shown(as.browser(), "deploy");
    assertThat(error(confirm(as.browser(), task(now, "A", login), answer))).isEqualTo("AGENT_RUN_PASSKEY_INCORRECT");
    assertThat(error(options(as.browser(), task(seen, "A", login)))).isEqualTo("AGENT_RUN_TASK_CHANGED");
    assertThat(shown(as.browser(), "deploy").path("state").asText()).isEqualTo("NEW");
  }

  @Test
  void aTaskGetsOneLoginOfAnAllowedKindForEachOfItsVariables() throws Exception {
    Ready as = ready();
    Running helper = started(as, "One");
    reported(helper, entry("deploy", "A", "B"));
    JsonNode task = shown(as.browser(), "deploy");
    UUID one = item(as.browser(), "One", SECRET, null);
    UUID two = item(as.browser(), "Two", "sk_synthetic_0123456789", "api-token");
    UUID phrase = item(as.browser(), "Three", "Synthetic backup phrase nobody uses!7", "backup-passphrase");
    Signed stranger = browserSignInPasswordOnly(owner().email());
    UUID foreign = item(stranger, "Theirs", SECRET, null);
    UUID trashed = item(as.browser(), "Gone", OTHER, null);
    assertThat(send(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
      .delete(ApiPaths.vaultItem(trashed.toString())).header("Origin", ORIGIN).header("Cookie", as.browser().cookie())
      .header(BrowserCsrfComponents.HEADER, as.browser().csrf())).getStatus()).isLessThan(300);
    for (ObjectNode incomplete : List.of(task(task, "A", one), task(task, "A", one, "C", two),
      task(task, "A", one, "B", one), task(task, "A", one, "B", two, "C", phrase)))
      assertThat(error(options(as.browser(), incomplete))).isEqualTo("AGENT_RUN_INVALID_REQUEST");
    for (UUID unfit : List.of(phrase, foreign, trashed, UUID.randomUUID()))
      assertThat(error(options(as.browser(), task(task, "A", one, "B", unfit)))).isEqualTo("AGENT_RUN_LOGIN_REFUSED");
    assertThat(taken(as, task(task, "A", one, "B", two)).getStatus()).isEqualTo(200);
    // Other logins for an allowed task need the passkey again.
    JsonNode allowed = shown(as.browser(), "deploy");
    assertThat(taken(as, task(allowed, "A", two, "B", one)).getStatus()).isEqualTo(200);
    assertThat(shown(as.browser(), "deploy").path("logins").path("A").asText()).isEqualTo(two.toString());
  }

  @Test
  void aNameIsAllowedOnOneHelperAtATime() throws Exception {
    Ready as = ready();
    Running one = started(as, "One");
    Running two = started(as, "Two");
    UUID login = item(as.browser(), "One", SECRET, null);
    reported(one, entry("deploy", "A"));
    JsonNode first = shown(as.browser(), "deploy");
    assertThat(taken(as, task(first, "A", login)).getStatus()).isEqualTo(200);
    reported(two, entry("deploy", "A"));
    JsonNode second = null;
    for (JsonNode task : list(as.browser()).path("tasks"))
      if (task.path("helper").asText().equals(two.id().toString()))
        second = task;
    assertThat(second.path("state").asText()).isEqualTo("NEW");
    assertThat(error(options(as.browser(), task(second, "A", login)))).isEqualTo("AGENT_RUN_ALLOWED_ELSEWHERE");
    assertThat(send(browserPost(RUNS + "/helpers/" + one.id() + "/remove", as.browser(), json())).getStatus())
      .isEqualTo(200);
    assertThat(works(one)).isFalse();
    assertThat(works(two)).isTrue();
    assertThat(taken(as, task(second, "A", login)).getStatus()).isEqualTo(200);
  }

  @Test
  void aListThatBreaksARuleIsRefusedWholeAndNothingOfItIsKept() throws Exception {
    Ready as = ready();
    Running helper = started(as, "One");
    reported(helper, entry("kept", "A"));
    List<ObjectNode> bad = new ArrayList<>(
      List.of(entry("Deploy", "A"), entry("a".repeat(41), "A"), entry("deploy"), entry("deploy", "1A"),
        entry("deploy", "PATH"), entry("deploy", "A", "B", "C", "D", "E", "F"), entry("deploy", "A", "A"),
        entry("deploy", "A").put("program", "node"), entry("deploy", "A").put("program", "//server/share/x"),
        entry("deploy", "A").put("program", "\\\\server\\share\\x"),
        entry("deploy", "A").put("program", "/\\server\\share\\x"), entry("deploy", "A").put("folder", "./site"),
        entry("deploy", "A").put("minutes", 0), entry("deploy", "A").put("minutes", 121),
        entry("deploy", "A").put("minutes", "10"), entry("deploy", "A").put("shell", true),
        entry("deploy", "A").put("program", "/bin/a\u202eb"), entry("deploy", "A").put("program", "/bin/a\nb")));
    for (String file : List.of("\\\\server\\share\\x", "//server/share/x", "/\\server\\x")) {
      ObjectNode entry = entry("deploy", "A");
      entry.withArray("watch").add(file);
      bad.add(entry);
    }
    for (String argument : List.of("a\nb", "\u001b[2J", "a\u200bb", "a\u00a0b", "a\u2003b", "a\u3164", "a\u115f",
      "a\u2800b", "a\u034fb", "a\ufe0fb", "a\udb40\udd00b", "a".repeat(4097))) {
      ObjectNode entry = entry("deploy", "A");
      entry.withArray("arguments").add(argument);
      bad.add(entry);
    }
    for (ObjectNode entry : bad) {
      var refused = report(helper, entry("fine", "A"), entry);
      assertThat(refused.getStatus()).as(entry.toString()).isEqualTo(400);
      assertThat(refused.getContentAsString()).isEqualTo("{\"error\":\"HELPER_TASKS_REFUSED\"}");
    }
    assertThat(report(helper, entry("twice", "A"), entry("twice", "A")).getStatus()).isEqualTo(400);
    ObjectNode[] many = new ObjectNode[21];
    for (int i = 0; i < many.length; i++)
      many[i] = entry("task-" + i, "A");
    assertThat(report(helper, many).getStatus()).isEqualTo(400);
    for (String body : List.of("", "[]", "{\"tasks\":[1]}", "{\"tasks\":[],\"more\":1}", "{\"tasks\":[],\"tasks\":[]}",
      "{\"tasks\":[]} {}", "{\"tasks\":" + "[".repeat(50) + "]".repeat(50) + "}"))
      assertThat(send(helperPost(ApiPaths.HELPER_TASKS, helper.session(), body)).getStatus()).as(body).isEqualTo(400);
    assertThat(
      send(helperPost(ApiPaths.HELPER_TASKS, helper.session(), " ".repeat(HelperGateFilter.MAX_TASKS_BYTES + 1)))
        .getStatus())
      .isEqualTo(413);
    assertThat(list(as.browser()).path("tasks")).hasSize(1);
    assertThat(shown(as.browser(), "kept").path("state").asText()).isEqualTo("NEW");
    // A folder named in Hebrew, a Windows path and the most that fits are fine.
    assertThat(reported(helper, entry("deploy", "A").put("folder", "/home/\u05d0\u05d1/site")).path("deploy").asText())
      .isEqualTo("NEW");
    assertThat(reported(helper,
      entry("deploy", "A").put("program", "C:\\Program Files\\nodejs\\node.exe").put("folder", "D:/site"))
      .path("deploy").asText()).isEqualTo("NEW");
    assertThat(reported(helper, java.util.Arrays.copyOf(many, 20))).hasSize(20);
  }

  // ---- agents that may ask -------------------------------------------------------------------------------------------

  @Test
  void onlyAConnectedAgentOnTheOwnersComputerCanBeLetAskAndNeverPastItsConnection() throws Exception {
    Ready as = ready();
    String claude = "https://claude.ai/oauth/claude-code-client-metadata";
    String local = "http://127.0.0.1:9/callback";
    UUID hosted = agent(as.owner(), claude, "https://claude.ai/api/mcp/auth_callback", Duration.ofDays(7), true);
    UUID waiting = agent(as.owner(), claude, local, Duration.ofDays(7), false);
    UUID delisted = agent(as.owner(), "https://delisted.example/agent", local, Duration.ofDays(7), true);
    UUID over = agent(as.owner(), claude, local, Duration.ofSeconds(-1), true);
    UUID theirs = agent(owner());
    assertThat(list(as.browser()).path("agents")).isEmpty();
    for (UUID id : List.of(hosted, waiting, delisted, over, theirs, UUID.randomUUID()))
      assertThat(error(options(as.browser(), asking(id, 1)))).isEqualTo("AGENT_RUN_NOT_FOUND");

    UUID agent = agent(as.owner(), claude, local, Duration.ofDays(2), true);
    JsonNode allowed = body(taken(as, asking(agent, 7)));
    assertThat(Duration.between(CLOCK.instant(), Instant.parse(allowed.path("mayAskUntil").asText())))
      .isLessThanOrEqualTo(Duration.ofDays(2)).isGreaterThan(Duration.ofDays(2).minusSeconds(60));
    // A shorter period replaces a longer one.
    JsonNode shorter = body(taken(as, asking(agent, 1)));
    assertThat(Instant.parse(shorter.path("mayAskUntil").asText()))
      .isBefore(Instant.parse(allowed.path("mayAskUntil").asText()));
    assertThat(count("agent_ask_permissions", as.owner())).isEqualTo(1);
    CLOCK.advance(86_400);
    Signed later = browserSignIn(as.owner());
    assertThat(list(later).path("agents").get(0).path("mayAskUntil").isNull()).isTrue();
    HelperTestAccess.clean(context);
    assertThat(count("agent_ask_permissions", as.owner())).isZero();
    // Disconnecting the agent takes it away too.
    Ready again = new Ready(as.owner(), later, as.key());
    assertThat(taken(again, asking(agent, 1)).getStatus()).isEqualTo(200);
    assertThat(send(browserPost(ApiPaths.ACCOUNT_AGENTS + "/" + agent + "/disconnect", later, json())).getStatus())
      .isEqualTo(200);
    assertThat(list(later).path("agents")).isEmpty();
  }

  // ---- everything that ends it ---------------------------------------------------------------------------------------

  @Test
  void whateverChangesHowTheOwnerSignsInEndsSessionsAndPermissionsAndKeepsTasks() throws Exception {
    Ready changed = ready();
    Running helper = set(changed);
    assertThat(changePassword(changed.browser(), PASSWORD, NEXT_PASSWORD).getStatus()).isEqualTo(200);
    assertEnded(changed, helper);

    Ready out = ready();
    helper = set(out);
    assertThat(send(post(ApiPaths.AUTH_LOGOUT_ALL).contentType("application/json")
      .header("Authorization", "Bearer " + out.owner().token())
      .content(json().put("accountPassword", PASSWORD).toString())).getStatus()).isEqualTo(200);
    assertEnded(out, helper);

    Ready required = ready();
    helper = set(required);
    assertThat(send(browserPost(ApiPaths.ACCOUNT_PASSKEYS_REQUIRED, required.browser(), json().put("required", true)
      .put("password", PASSWORD).put("passkey", required.key().sign(check(required.browser(), "required")))))
      .getStatus()).isEqualTo(200);
    assertEnded(required, helper);

    // Removing one of two passkeys ends nothing; removing the last one does.
    Ready last = ready();
    addPasskey(last.owner(), last.browser());
    helper = set(last);
    JsonNode keys = body(send(browserGet(ApiPaths.ACCOUNT_PASSKEYS, last.browser()))).path("passkeys");
    assertThat(removePasskey(last, keys.get(1))).isEqualTo(200);
    assertThat(works(helper)).isTrue();
    assertThat(removePasskey(last, keys.get(0))).isEqualTo(200);
    assertEnded(last, helper);

    Ready off = ready();
    helper = set(off);
    assertThat(send(browserPost(ApiPaths.ACCOUNT_SECOND_FACTOR_DISABLE, off.browser(),
      json().put("password", PASSWORD).put("code", nextCode(off.owner())))).getStatus()).isEqualTo(200);
    assertEnded(off, helper);

    // Signing out of one browser doesn't: the helper was started for twelve hours, not for that session.
    Ready stays = ready();
    helper = set(stays);
    send(control(post(ApiPaths.BROWSER_LOGOUT)).header("Cookie", stays.browser().cookie())
      .header(BrowserCsrfComponents.HEADER, stays.browser().csrf()).content("{}"));
    assertThat(works(helper)).isTrue();
    // An owner who is deleted has nothing.
    jdbc.update("DELETE FROM users WHERE id = ?", stays.owner().id());
    for (String table : List.of("agent_helpers", "agent_helper_sessions", "agent_tasks", "agent_ask_permissions"))
      assertThat(count(table, stays.owner())).isZero();
  }

  /** A started helper with an allowed task, and an agent that may ask. */
  private Running set(Ready as) throws Exception {
    Running helper = started(as, "One");
    reported(helper, entry("deploy", "A"));
    assertThat(taken(as, task(shown(as.browser(), "deploy"), "A", item(as.browser(), "One", SECRET, null))).getStatus())
      .isEqualTo(200);
    assertThat(taken(as, asking(agent(as.owner()), 7)).getStatus()).isEqualTo(200);
    assertThat(works(helper)).isTrue();
    return helper;
  }

  private void assertEnded(Ready as, Running helper) throws Exception {
    assertThat(works(helper)).isFalse();
    assertThat(List.of(count("agent_helper_sessions", as.owner()), count("agent_ask_permissions", as.owner())))
      .containsOnly(0);
    assertThat(List.of(count("agent_helpers", as.owner()), count("agent_tasks", as.owner()))).containsOnly(1);
    assertThat(events(as.owner(), "AGENT_HELPER_END", "SUCCESS")).isEqualTo(1);
  }

  private int removePasskey(Ready as, JsonNode passkey) throws Exception {
    return send(browserPost(ApiPaths.ACCOUNT_PASSKEYS + "/" + passkey.path("id").asText() + "/remove", as.browser(),
      json().put("password", PASSWORD))).getStatus();
  }

  /** ADR-0047 §8: the record is part of the step, so without it nothing starts, is allowed or ends. */
  @Test
  void nothingHappensWhenItsEventCannotBeWritten() throws Exception {
    Ready as = ready();
    Running helper = started(as, "One");
    reported(helper, entry("deploy", "A"));
    ObjectNode allow = task(shown(as.browser(), "deploy"), "A", item(as.browser(), "One", SECRET, null));
    ObjectNode ask = asking(agent(as.owner()), 1);
    String toAllow = answer(as, allow);
    String toAsk = answer(as, ask);
    String code = code(as, newHelper("Two"));
    jdbc.execute("ALTER TABLE security_events RENAME COLUMN http_status TO http_status_hidden");
    try {
      assertThat(error(confirm(as.browser(), allow, toAllow))).isEqualTo("AGENT_RUN_FAILED");
      assertThat(error(confirm(as.browser(), ask, toAsk))).isEqualTo("AGENT_RUN_FAILED");
      assertThat(error(send(exchange(code)))).isEqualTo("HELPER_FAILED");
      assertThat(error(send(helperPost(ApiPaths.HELPER_END, helper.session(), "")))).isEqualTo("HELPER_FAILED");
      assertThat(error(send(browserPost(RUNS + "/helpers/" + helper.id() + "/remove", as.browser(), json()))))
        .isEqualTo("AGENT_RUN_FAILED");
      assertThat(changePassword(as.browser(), PASSWORD, NEXT_PASSWORD).getStatus()).isGreaterThanOrEqualTo(500);
    } finally {
      jdbc.execute("ALTER TABLE security_events RENAME COLUMN http_status_hidden TO http_status");
    }
    assertThat(works(helper)).isTrue();
    assertThat(wrongAnswers(as.owner())).isZero();
    assertThat(shown(as.browser(), "deploy").path("state").asText()).isEqualTo("NEW");
    assertThat(count("agent_ask_permissions", as.owner())).isZero();
    // The same answers and the same code work once the record can be written.
    assertThat(confirm(as.browser(), allow, toAllow).getStatus()).isEqualTo(200);
    assertThat(confirm(as.browser(), ask, toAsk).getStatus()).isEqualTo(200);
    assertThat(send(exchange(code)).getStatus()).isEqualTo(200);
  }

  // ---- rows that someone changed ----------------------------------------------------------------------------------------

  @Test
  void aRowThatKeynestDidNotWriteGivesNothing() throws Exception {
    Ready as = ready();
    Running helper = started(as, "One");
    reported(helper, entry("deploy", "A"));
    UUID agent = agent(as.owner());
    assertThat(taken(as, asking(agent, 1)).getStatus()).isEqualTo(200);
    var far = CLOCK.instant().plus(Duration.ofDays(6)).atOffset(ZoneOffset.UTC);

    // A state or a period that only the database says.
    jdbc.update("UPDATE agent_tasks SET state = 'ALLOWED', allowed_at = ? WHERE owner_id = ?", far, as.owner().id());
    JsonNode task = list(as.browser()).path("tasks").get(0);
    assertThat(task.path("readable").asBoolean()).isFalse();
    assertThat(error(options(as.browser(), task(task, "A", UUID.randomUUID())))).isEqualTo("AGENT_RUN_NOT_FOUND");
    assertThat(reported(helper, entry("deploy", "A")).path("deploy").asText()).isEqualTo("NEW");
    jdbc.update("UPDATE agent_ask_permissions SET expires_at = ? WHERE owner_id = ?", far, as.owner().id());
    assertThat(list(as.browser()).path("agents").get(0).path("mayAskUntil").isNull()).isTrue();

    // A session moved to another helper of the same owner, a code made into a session, and a longer session.
    String code = code(as, newHelper("Two"));
    UUID second = UUID.randomUUID();
    for (JsonNode one : list(as.browser()).path("helpers"))
      if (!one.path("id").asText().equals(helper.id().toString()))
        second = UUID.fromString(one.path("id").asText());
    jdbc.update("UPDATE agent_helper_sessions SET kind = 'SESSION' WHERE helper_id = ?", second);
    assertThat(send(exchange(code)).getStatus()).isEqualTo(401);
    // The list shows a started helper only when its seal fits, which says that this was a code.
    assertThat(list(as.browser()).path("helpers").findValuesAsText("state")).containsExactlyInAnyOrder("STARTED",
      "STOPPED");
    jdbc.update("DELETE FROM agent_helper_sessions WHERE helper_id = ?", second);
    jdbc.update("UPDATE agent_helper_sessions SET helper_id = ? WHERE helper_id = ?", second, helper.id());
    assertThat(works(new Running(second, helper.session()))).isFalse();
    jdbc.update("UPDATE agent_helper_sessions SET helper_id = ? WHERE helper_id = ?", helper.id(), second);
    assertThat(works(helper)).isTrue();
    assertThat(send(browserPost(RUNS + "/helpers/" + second + "/remove", as.browser(), json())).getStatus())
      .isEqualTo(200);
    jdbc.update("UPDATE agent_helper_sessions SET expires_at = ? WHERE owner_id = ?", far, as.owner().id());
    assertThat(works(helper)).isFalse();
    assertThat(list(as.browser()).path("helpers").get(0).path("state").asText()).isEqualTo("STOPPED");
    // Another owner's sealed name under this owner's helper.
    Ready stranger = ready();
    Running other = started(stranger, "Theirs");
    jdbc
      .update("UPDATE agent_helpers SET sealed_details = (SELECT o.sealed_details FROM agent_helpers o WHERE o.id = ?) "
        + "WHERE id = ?", other.id(), helper.id());
    assertThat(list(as.browser()).path("helpers").get(0).path("name").isNull()).isTrue();
    assertThat(error(options(as.browser(), knownHelper(helper.id())))).isEqualTo("AGENT_RUN_NOT_FOUND");
    // It can still be removed.
    assertThat(send(browserPost(RUNS + "/helpers/" + helper.id() + "/remove", as.browser(), json())).getStatus())
      .isEqualTo(200);
  }

  @Test
  void anotherOwnerCanNeitherSeeNorChangeAnything() throws Exception {
    Ready as = ready();
    Running helper = set(as);
    String task = shown(as.browser(), "deploy").path("id").asText();
    String agent = list(as.browser()).path("agents").get(0).path("id").asText();
    Ready stranger = ready();
    JsonNode seen = list(stranger.browser());
    assertThat(List.of(seen.path("helpers").size(), seen.path("tasks").size(), seen.path("agents").size()))
      .containsOnly(0);
    assertThat(error(options(stranger.browser(), knownHelper(helper.id())))).isEqualTo("AGENT_RUN_NOT_FOUND");
    for (String path : List.of("/helpers/" + helper.id() + "/remove", "/tasks/" + task + "/disallow",
      "/agents/" + agent + "/disallow", "/helpers/" + UUID.randomUUID() + "/remove", "/helpers/not-an-id/remove")) {
      var refused = send(browserPost(RUNS + path, stranger.browser(), json()));
      assertThat(refused.getStatus()).isEqualTo(404);
      assertThat(refused.getContentAsString()).isEqualTo("{\"error\":\"AGENT_RUN_NOT_FOUND\"}");
    }
    assertThat(works(helper)).isTrue();
    assertThat(shown(as.browser(), "deploy").path("state").asText()).isEqualTo("ALLOWED");
  }

  // ---- credentials ---------------------------------------------------------------------------------------------------

  @Test
  void aHelpersSessionOpensItsOwnRoutesAndNothingElse() throws Exception {
    Ready as = ready();
    Running helper = set(as);
    UUID item = item(as.browser(), "Two", OTHER, null);
    String start = code(as, newHelper("Two"));
    int refused = 0;
    int own = 0;
    for (RouteAccessCatalog.Route route : catalog.routes()) {
      if (route.access() == RouteAccessCatalog.Access.PUBLIC)
        continue;
      String path = route.pattern().replace("{id}", item.toString()).replace("{providerId}", "openai");
      if (route.access() == RouteAccessCatalog.Access.HELPER) {
        own++;
        // Nothing but a helper's session opens these.
        for (String credential : List.of(as.owner().token(), start, "kna_" + "A".repeat(43),
          "keynest_run_" + "A".repeat(43), "keynest_helper_" + "A".repeat(43), ""))
          assertThat(send(helperPost(path, credential, tasks())).getStatus()).as(path).isEqualTo(401);
        assertThat(send(post(path).contentType("application/json").content(tasks())).getStatus()).isEqualTo(401);
        // Not for a web page, and never beside another credential.
        assertThat(send(browserPost(path, as.browser(), json())).getStatus()).isEqualTo(403);
        assertThat(
          send(helperPost(path, helper.session(), tasks()).header("Sec-Fetch-Site", "same-origin")).getStatus())
          .isEqualTo(403);
        assertThat(
          send(helperPost(path, helper.session(), tasks()).header("Cookie", as.browser().cookie())).getStatus())
          .isEqualTo(401);
        assertThat(
          send(helperPost(path, helper.session(), tasks()).header("Authorization", "Bearer " + as.owner().token()))
            .getStatus())
          .isEqualTo(401);
        continue;
      }
      for (String credential : List.of(helper.session(), start)) {
        refused++;
        var answer = send(request(HttpMethod.valueOf(route.method()), path).contentType("application/json")
          .content("{}").header("Authorization", "Bearer " + credential));
        assertThat(answer.getStatus()).as(route.method() + " " + path).isEqualTo(401);
      }
    }
    assertThat(own).isEqualTo(6);
    assertThat(refused).isGreaterThan(80);
    assertThat(works(helper)).isTrue();
    assertThat(
      send(post(ApiPaths.HELPER_SESSION).header("Origin", ORIGIN).contentType("application/json").content("{}"))
        .getStatus())
      .isEqualTo(403);
    for (String odd : List.of(ApiPaths.HELPER, ApiPaths.HELPER + "/else", ApiPaths.HELPER_TASKS + "/"))
      assertThat(send(helperPost(odd, helper.session(), tasks())).getStatus()).as(odd).isIn(401, 404);
    assertThat(send(get(ApiPaths.HELPER_TASKS).header("Authorization", "Bearer " + helper.session())).getStatus())
      .isIn(401, 404, 405);
  }

  /** A bearer session can see and take away; giving access takes the browser that the passkey is in. */
  @Test
  void aBearerSessionCanTakeAwayAndNeverGiveAndACookieNeedsItsToken() throws Exception {
    Ready as = ready();
    Running helper = set(as);
    String task = shown(as.browser(), "deploy").path("id").asText();
    String agent = list(as.browser()).path("agents").get(0).path("id").asText();
    String bearer = "Bearer " + as.owner().token();
    List<String> gives = List.of("/options", "/helpers/start", "/tasks/" + task + "/allow",
      "/agents/" + agent + "/allow");
    List<String> takes = List.of("/agents/" + agent + "/disallow", "/tasks/" + task + "/disallow",
      "/helpers/" + helper.id() + "/remove");
    for (String path : gives)
      assertThat(
        error(send(post(RUNS + path).contentType("application/json").header("Authorization", bearer).content("{}"))))
        .as(path).isEqualTo("AGENT_RUN_BROWSER_SESSION_REQUIRED");
    List<String> all = new ArrayList<>(gives);
    all.addAll(takes);
    for (String path : all) {
      assertThat(send(post(RUNS + path).contentType("application/json").header("Origin", ORIGIN)
        .header("Cookie", as.browser().cookie()).content("{}")).getStatus()).as(path).isIn(401, 403);
      assertThat(send(post(RUNS + path).contentType("application/json").header("Origin", "https://evil.example")
        .header("Cookie", as.browser().cookie()).header(BrowserCsrfComponents.HEADER, as.browser().csrf())
        .content("{}")).getStatus()).as(path).isIn(401, 403);
      assertThat(send(post(RUNS + path).contentType("application/json").content("{}")).getStatus()).isEqualTo(401);
    }
    assertThat(shown(as.browser(), "deploy").path("state").asText()).isEqualTo("ALLOWED");
    assertThat(send(get(RUNS).header("Authorization", bearer)).getStatus()).isEqualTo(200);
    for (String path : takes)
      assertThat(send(post(RUNS + path).contentType("application/json").header("Authorization", bearer).content("{}"))
        .getStatus()).as(path).isEqualTo(200);
    assertThat(works(helper)).isFalse();
  }
}
