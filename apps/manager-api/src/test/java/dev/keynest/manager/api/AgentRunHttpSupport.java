package dev.keynest.manager.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.keynest.manager.agent.AgentCaller;
import dev.keynest.manager.agentrun.AgentRuns;
import dev.keynest.manager.auth.secondfactor.TestAuthenticator;
import dev.keynest.manager.helper.Helpers;
import dev.keynest.manager.http.ApiPaths;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** Helpers, tasks and agents that may ask, over HTTP, for the tests of agent runs (ADR-0047). */
abstract class AgentRunHttpSupport extends RunTokenHttpSupport {
  static final String RUNS = ApiPaths.ACCOUNT_AGENT_RUNS;
  /** Only ever in a task file or a helper's name, so they may appear in no log and no stored row. */
  static final String PROGRAM = "/home/canary-4f1c/bin/node";
  static final String ARGUMENT = "--canary-argument=91be";
  static final String HELPER_NAME = "Canary laptop 7d2a";
  static final String TASK_NAME = "deploy-canary-83bb";
  static final String VARIABLE = "CANARY_VARIABLE_55E0";
  /** Every start code and session that any case was given. */
  static final List<String> ISSUED = Collections.synchronizedList(new ArrayList<>());

  @Autowired
  Helpers helpers;
  @Autowired
  AgentRuns agentRuns;

  /** An owner with a passkey and a browser session. */
  record Ready(Owner owner, Signed browser, TestAuthenticator key) {
  }

  /** A started helper. */
  record Running(UUID id, String session) {
  }

  Ready ready() throws Exception {
    Owner owner = enabledOwner();
    Signed browser = browserSignIn(owner);
    return new Ready(owner, browser, addPasskey(owner, browser));
  }

  // ---- the owner's steps ---------------------------------------------------------------------------------------------

  MockHttpServletResponse options(Signed browser, ObjectNode step) throws Exception {
    return send(browserPost(ApiPaths.ACCOUNT_AGENT_RUNS_OPTIONS, browser, step));
  }

  /** The key's answer to a challenge made for {@code step}. */
  String answer(Ready as, ObjectNode step) throws Exception {
    var asked = options(as.browser(), step);
    assertThat(asked.getStatus()).as(asked.getContentAsString()).isEqualTo(200);
    JsonNode options = body(asked).path("passkey");
    assertThat(options.path("userVerification").asText()).isEqualTo("required");
    return as.key().sign(options);
  }

  static ObjectNode newHelper(String name) {
    return json().put("step", "helper").put("name", name);
  }

  static ObjectNode knownHelper(UUID id) {
    return json().put("step", "helper").put("helper", id.toString());
  }

  static ObjectNode task(JsonNode shown, Object... logins) {
    ObjectNode step = json().put("step", "task").put("task", shown.path("id").asText()).put("version",
      shown.path("version").asLong());
    ObjectNode chosen = step.putObject("logins");
    for (int i = 0; i < logins.length; i += 2)
      chosen.put((String) logins[i], logins[i + 1].toString());
    return step;
  }

  static ObjectNode asking(UUID connection, int days) {
    return json().put("step", "agent").put("agent", connection.toString()).put("days", days);
  }

  /** Confirms the step an options request named, with this answer. */
  MockHttpServletResponse confirm(Signed browser, ObjectNode step, String passkey) throws Exception {
    ObjectNode body = step.deepCopy();
    String kind = body.remove("step").asText();
    String path = switch (kind) {
      case "helper" -> ApiPaths.ACCOUNT_HELPERS_START;
      case "task" -> RUNS + "/tasks/" + body.remove("task").asText() + "/allow";
      case "run" -> ApiPaths.ACCOUNT_RUNS + "/" + body.remove("run").asText() + "/approve";
      default -> RUNS + "/agents/" + body.remove("agent").asText() + "/allow";
    };
    return send(browserPost(path, browser, body.put("passkey", passkey)));
  }

  MockHttpServletResponse taken(Ready as, ObjectNode step) throws Exception {
    return confirm(as.browser(), step, answer(as, step));
  }

  /** The code of a start that the owner confirmed. */
  String code(Ready as, ObjectNode step) throws Exception {
    var started = taken(as, step);
    assertThat(started.getStatus()).as(started.getContentAsString()).isEqualTo(200);
    return issued(body(started).path("code").asText());
  }

  Running started(Ready as, String name) throws Exception {
    return exchanged(as, code(as, newHelper(name)), name);
  }

  Running exchanged(Ready as, String code, String name) throws Exception {
    var answer = send(exchange(code));
    assertThat(answer.getStatus()).as(answer.getContentAsString()).isEqualTo(200);
    assertThat(body(answer).path("name").asText()).isEqualTo(name);
    for (JsonNode helper : list(as.browser()).path("helpers"))
      if (helper.path("name").asText().equals(name))
        return new Running(UUID.fromString(helper.path("id").asText()), issued(body(answer).path("session").asText()));
    throw new AssertionError("no such helper");
  }

  static String issued(String secret) {
    assertThat(secret).matches("keynest_(start|helper)_[A-Za-z0-9_-]{43}");
    ISSUED.add(secret);
    return secret;
  }

  JsonNode list(Signed browser) throws Exception {
    var answer = send(browserGet(RUNS, browser));
    assertThat(answer.getStatus()).as(answer.getContentAsString()).isEqualTo(200);
    assertThat(answer.getHeader("Cache-Control")).contains("no-store");
    return body(answer);
  }

  /** The owner's only task of this name. */
  JsonNode shown(Signed browser, String name) throws Exception {
    for (JsonNode task : list(browser).path("tasks"))
      if (task.path("name").asText().equals(name))
        return task;
    throw new AssertionError("no such task");
  }

  // ---- the helper's requests -----------------------------------------------------------------------------------------

  static MockHttpServletRequestBuilder exchange(String code) {
    return post(ApiPaths.HELPER_SESSION).contentType("application/json").content(json().put("code", code).toString());
  }

  static MockHttpServletRequestBuilder helperPost(String path, String session, String content) {
    return post(path).contentType("application/json").header("Authorization", "Bearer " + session).content(content);
  }

  static ObjectNode entry(String name, String... secrets) {
    ObjectNode entry = json().put("name", name).put("program", PROGRAM);
    entry.putArray("arguments").add("deploy.mjs").add(ARGUMENT);
    entry.put("folder", "/home/canary-4f1c/website");
    for (String secret : secrets)
      entry.withArray("secrets").add(secret);
    entry.putArray("watch").add("package.json").add("scripts/deploy.mjs");
    return entry.put("minutes", 10);
  }

  static String tasks(ObjectNode... entries) {
    ObjectNode body = json();
    var list = body.putArray("tasks");
    for (ObjectNode entry : entries)
      list.add(entry);
    return body.toString();
  }

  MockHttpServletResponse report(Running helper, ObjectNode... entries) throws Exception {
    return send(helperPost(ApiPaths.HELPER_TASKS, helper.session(), tasks(entries)));
  }

  JsonNode reported(Running helper, ObjectNode... entries) throws Exception {
    var answer = report(helper, entries);
    assertThat(answer.getStatus()).as(answer.getContentAsString()).isEqualTo(200);
    return body(answer).path("tasks");
  }

  /** Whether the gate lets the session on and a step for it would be taken, without changing its tasks. */
  boolean works(Running helper) throws Exception {
    var answer = send(helperPost(ApiPaths.HELPER_TASKS, helper.session(), "{\"tasks\":\"none\"}"));
    assertThat(answer.getStatus()).isIn(400, 401);
    byte[] digest = Helpers.digestOf(helper.session()).orElse(new byte[0]);
    return helpers.during(digest, caller -> caller.helper().equals(helper.id())).orElse(false)
      && answer.getStatus() == 400;
  }

  // ---- runs ----------------------------------------------------------------------------------------------------------

  /** Until build step 5 gives agents their tools, a test asks where a tool will. */
  AgentRuns.Answer ask(Owner owner, UUID agent, String task) {
    return agentRuns.ask(new AgentCaller(agent, owner.id()), task);
  }

  UUID asked(Owner owner, UUID agent, String task) {
    var answer = ask(owner, agent, task);
    assertThat(answer.refused()).isNull();
    assertThat(answer.state()).isEqualTo("waiting");
    return answer.run();
  }

  /** What the agent is told: the state, with the exit code of a finished run; {@code none} when it has no such run. */
  String told(Owner owner, UUID agent, UUID run) {
    return agentRuns.result(new AgentCaller(agent, owner.id()), run)
      .map(result -> result.state() + (result.exit() == null ? "" : " " + result.exit())).orElse("none");
  }

  static String fingerprint(char digit) {
    return String.valueOf(digit).repeat(64);
  }

  /** What a helper finds for this entry: the same made-up fingerprint for the program and for each file. */
  static ObjectNode found(ObjectNode entry) {
    ObjectNode found = json();
    found.set("task", entry);
    found.put("program", fingerprint('a'));
    ObjectNode watched = found.putObject("watched");
    entry.path("watch").forEach(file -> watched.put(file.asText(), fingerprint('b')));
    return found;
  }

  MockHttpServletResponse helperStep(Running helper, UUID run, String step, String content) throws Exception {
    return send(helperPost(ApiPaths.HELPER + "/runs/" + run + "/" + step, helper.session(), content));
  }

  MockHttpServletResponse files(Running helper, UUID run, ObjectNode found) throws Exception {
    return helperStep(helper, run, "files", found.toString());
  }

  MockHttpServletResponse pickUp(Running helper, UUID run, ObjectNode found) throws Exception {
    return helperStep(helper, run, "pick-up", found.toString());
  }

  JsonNode work(Running helper) throws Exception {
    var answer = send(helperPost(ApiPaths.HELPER_WORK, helper.session(), ""));
    assertThat(answer.getStatus()).as(answer.getContentAsString()).isEqualTo(200);
    return body(answer);
  }

  JsonNode runs(Signed browser) throws Exception {
    var answer = send(browserGet(ApiPaths.ACCOUNT_RUNS, browser));
    assertThat(answer.getStatus()).as(answer.getContentAsString()).isEqualTo(200);
    assertThat(answer.getHeader("Cache-Control")).contains("no-store");
    return body(answer);
  }

  /** The run as its owner sees it, open or ended. */
  JsonNode run(Signed browser, UUID run) throws Exception {
    JsonNode all = runs(browser);
    for (String part : List.of("open", "ended"))
      for (JsonNode one : all.path(part))
        if (one.path("id").asText().equals(run.toString()))
          return one;
    throw new AssertionError("no such run");
  }

  ObjectNode approval(Signed browser, UUID run) throws Exception {
    return json().put("step", "run").put("run", run.toString()).put("version",
      run(browser, run).path("version").asLong());
  }

  MockHttpServletResponse decline(Signed browser, UUID run) throws Exception {
    return send(browserPost(ApiPaths.ACCOUNT_RUNS + "/" + run + "/decline", browser, json()));
  }

  // ---- connected agents ----------------------------------------------------------------------------------------------

  /** A connected agent on the owner's own computer, as approving and exchanging leave it. */
  UUID agent(Owner owner) {
    return agent(owner, "https://claude.ai/oauth/claude-code-client-metadata", "http://localhost:51763/callback",
      Duration.ofDays(7), true);
  }

  UUID agent(Owner owner, String client, String returnAddress, Duration lasts, boolean exchanged) {
    UUID id = UUID.randomUUID();
    Instant now = CLOCK.instant();
    var at = now.atOffset(ZoneOffset.UTC);
    byte[] digest = new byte[32];
    java.util.concurrent.ThreadLocalRandom.current().nextBytes(digest);
    jdbc.update(
      "INSERT INTO agent_connections (id, owner_id, client_id, name, scope, resource, return_address, approved_at, "
        + "expires_at, code_expires_at, exchanged_at, " + (exchanged ? "token_digest" : "code_digest, code_challenge")
        + ") VALUES (?,?,?,'Claude Code','keynest:public-rules',?,?,?,?,?,?,?" + (exchanged ? ")" : ",'c')"),
      id, owner.id(), client, ORIGIN + "/api/v1/mcp", returnAddress, at, now.plus(lasts).atOffset(ZoneOffset.UTC),
      now.plusSeconds(60).atOffset(ZoneOffset.UTC), exchanged ? at : null, digest);
    return id;
  }

  int count(String table, Owner owner) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM " + table + " WHERE owner_id = ?", Integer.class, owner.id());
  }

  int wrongAnswers(Owner owner) {
    return jdbc.queryForObject("SELECT agent_wrong_answers FROM users WHERE id = ?", Integer.class, owner.id());
  }
}
