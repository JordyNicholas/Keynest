package dev.keynest.manager.api;

import dev.keynest.manager.agent.AgentConnections;
import dev.keynest.manager.agentrun.AgentRunFailure;
import dev.keynest.manager.agentrun.AgentRunSteps;
import dev.keynest.manager.agentrun.AgentRuns;
import dev.keynest.manager.auth.AuthenticatedSession;
import dev.keynest.manager.auth.RequestOwner;
import dev.keynest.manager.config.AgentRunProperties;
import dev.keynest.manager.helper.AskPermissions;
import dev.keynest.manager.helper.HelperTasks;
import dev.keynest.manager.helper.Helpers;
import dev.keynest.manager.helper.RunPlan;
import dev.keynest.manager.helper.Runs;
import dev.keynest.manager.helper.TaskEntry;
import dev.keynest.manager.http.ApiPaths;
import dev.keynest.manager.http.SecretBody;
import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import static dev.keynest.manager.agentrun.AgentRunFailure.Code.*;

/**
 * The owner's side of agent runs (ADR-0047): what there is, and the four steps that give access, each in two
 * requests, one for a passkey challenge made for exactly that step and one that confirms it. Listing and taking access
 * away need only a session, a bearer one too. The start code is in one answer only, the one that made it.
 */
@RestController
public class AgentRunController {
  private final AgentRunSteps setup;
  private final Helpers helpers;
  private final HelperTasks tasks;
  private final AskPermissions asking;
  private final AgentConnections agents;
  private final AgentRuns runs;

  public AgentRunController(AgentRunSteps setup, Helpers helpers, HelperTasks tasks, AskPermissions asking,
    AgentConnections agents, AgentRuns runs) {
    this.setup = setup;
    this.helpers = helpers;
    this.tasks = tasks;
    this.asking = asking;
    this.agents = agents;
    this.runs = runs;
  }

  @GetMapping(path = ApiPaths.ACCOUNT_AGENT_RUNS, produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<Map<String, Object>> list(HttpServletRequest request) {
    UUID owner = RequestOwner.require(request).getId();
    try {
      return noStore(everything(owner));
    } catch (RuntimeException unavailable) {
      // No SQL, row or key detail leaves this boundary.
      throw new AgentRunFailure(AGENT_RUN_FAILED);
    }
  }

  private Map<String, Object> everything(UUID owner) {
    List<Object> agentViews = new ArrayList<>();
    Map<UUID, AskPermissions.Period> periods = asking.current(owner);
    for (var agent : agents.onThisComputer(owner)) {
      var period = periods.get(agent.id());
      agentViews.add(new RedactedBody().with("id", agent.id().toString()).with("name", agent.name())
        .with("connectedAt", agent.approvedAt().toString()).with("connectedUntil", agent.expiresAt().toString())
        .with("mayAskUntil", period == null ? null : period.expiresAt().toString()));
    }
    // Every page of this feature shows this sentence until the independent review has passed (ADR-0047 §9).
    return new RedactedBody().with("unreviewed", AgentRunProperties.MADE_UP_LOGINS_ONLY)
      .with("helperLimit", Helpers.MAX_PER_OWNER).with("askDays", AskPermissions.DAYS)
      .with("helpers", helpers.list(owner).stream().map(AgentRunController::view).toList())
      .with("tasks", tasks.list(owner).stream().map(AgentRunController::view).toList()).with("agents", agentViews);
  }

  /** Passkey request options for the one step the body names. */
  @PostMapping(path = ApiPaths.ACCOUNT_AGENT_RUNS_OPTIONS, produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<Map<String, Object>> options(HttpServletRequest request) {
    AuthenticatedSession browser = browser(request);
    return noStore(new RedactedBody().with("passkey", setup.options(browser, AgentRunRequest.read(request).named())));
  }

  /** Starts a helper: answers with the code to paste into its window. Ends what that helper had. */
  @PostMapping(path = ApiPaths.ACCOUNT_HELPERS_START, produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<Map<String, Object>> start(HttpServletRequest request) {
    AuthenticatedSession browser = browser(request);
    AgentRunRequest body = AgentRunRequest.read(request);
    Helpers.StartCode made = setup.confirm(browser, body.startHelper(), body.passkey());
    // The event comes when the code is used, because that is when a helper starts.
    stored(request);
    return noStore(SecretBody.of("helper", made.helper().toString(), "name", made.name(), "code", made.code(),
      "expiresAt", made.expiresAt().toString()));
  }

  @PostMapping(path = ApiPaths.ACCOUNT_HELPER_REMOVE, produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<Map<String, Object>> remove(HttpServletRequest request, @PathVariable("id") String id) {
    UUID owner = RequestOwner.require(request).getId();
    return taken("removed", () -> helpers.remove(owner, id(id)));
  }

  @PostMapping(path = ApiPaths.ACCOUNT_TASK_ALLOW, produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<Map<String, Object>> allowTask(HttpServletRequest request, @PathVariable("id") String id) {
    AuthenticatedSession browser = browser(request);
    AgentRunRequest body = AgentRunRequest.read(request);
    var allowedAt = setup.confirm(browser, body.allowTask(id(id)), body.passkey());
    stored(request);
    return noStore(Map.of("allowedAt", allowedAt.toString()));
  }

  /** Takes back an allowed task, and the logins chosen for it. */
  @PostMapping(path = ApiPaths.ACCOUNT_TASK_DISALLOW, produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<Map<String, Object>> disallowTask(HttpServletRequest request, @PathVariable("id") String id) {
    UUID owner = RequestOwner.require(request).getId();
    return taken("disallowed", () -> tasks.disallow(owner, id(id)));
  }

  /** Lets a connected agent ask for runs, for 1 or 7 days and never past its connection's end. */
  @PostMapping(path = ApiPaths.ACCOUNT_ASKING_ALLOW, produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<Map<String, Object>> allowAsking(HttpServletRequest request, @PathVariable("id") String id) {
    AuthenticatedSession browser = browser(request);
    AgentRunRequest body = AgentRunRequest.read(request);
    var period = setup.confirm(browser, body.letAsk(id(id)), body.passkey());
    stored(request);
    return noStore(Map.of("mayAskUntil", period.expiresAt().toString()));
  }

  @PostMapping(path = ApiPaths.ACCOUNT_ASKING_DISALLOW, produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<Map<String, Object>> disallowAsking(HttpServletRequest request, @PathVariable("id") String id) {
    UUID owner = RequestOwner.require(request).getId();
    return taken("disallowed", () -> asking.disallow(owner, id(id)));
  }

  // ---- runs ----------------------------------------------------------------------------------------------------------

  /** What agents ask for now, each with all that would happen, and how the latest runs ended. */
  @GetMapping(path = ApiPaths.ACCOUNT_RUNS, produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<Map<String, Object>> runs(HttpServletRequest request) {
    UUID owner = RequestOwner.require(request).getId();
    AgentRuns.Listed listed;
    try {
      listed = runs.list(owner);
    } catch (RuntimeException unavailable) {
      // No SQL, row or key detail leaves this boundary.
      throw new AgentRunFailure(AGENT_RUN_FAILED);
    }
    return noStore(new RedactedBody().with("unreviewed", AgentRunProperties.MADE_UP_LOGINS_ONLY)
      .with("open", listed.open().stream().map(AgentRunController::view).toList())
      .with("ended", listed.ended().stream().map(AgentRunController::receipt).toList()));
  }

  /** Approves one run, exactly as the owner was shown it. */
  @PostMapping(path = ApiPaths.ACCOUNT_RUN_APPROVE, produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<Map<String, Object>> approve(HttpServletRequest request, @PathVariable("id") String id) {
    AuthenticatedSession browser = browser(request);
    AgentRunRequest body = AgentRunRequest.read(request);
    var until = setup.confirm(browser, body.approveRun(id(id)), body.passkey());
    stored(request);
    return noStore(Map.of("approvedUntil", until.toString()));
  }

  @PostMapping(path = ApiPaths.ACCOUNT_RUN_DECLINE, produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<Map<String, Object>> decline(HttpServletRequest request, @PathVariable("id") String id) {
    UUID owner = RequestOwner.require(request).getId();
    return taken("declined", () -> {
      runs.decline(owner, id(id));
      return true;
    });
  }

  /** Before the files are known the owner sees what was asked for and that Keynest is still checking. */
  private static Map<String, Object> view(AgentRuns.Shown shown) {
    Runs.Seen run = shown.run();
    TaskEntry entry = run.plan().entry();
    Runs.Seen before = shown.before();
    return receipt(run).with("version", run.version()).with("endsAt", text(run.endsAt()))
      .with("agentConnectedAt", text(run.plan().agentConnectedAt()))
      .with("helperStartedAt", text(run.plan().helperStartedAt())).with("program", entry.program())
      .with("arguments", entry.arguments()).with("folder", entry.folder()).with("watch", entry.watch())
      .with("minutes", entry.minutes()).with("lastApproved", before == null ? null : receipt(before))
      .with("programChanged", shown.programChanged()).with("changedFiles", shown.changedFiles());
  }

  /** {@code readable} is false, and the names are missing, for a row that can't be opened. */
  private static RedactedBody receipt(Runs.Seen run) {
    RunPlan plan = run.plan();
    var view = new RedactedBody().with("id", run.id().toString()).with("state", run.state())
      .with("askedAt", text(run.askedAt())).with("approvedAt", text(run.approvedAt()))
      .with("startedAt", text(run.releasedAt())).with("endedAt", text(run.endedAt())).with("readable", plan != null);
    if (plan != null) {
      var logins = new RedactedBody();
      plan.logins().forEach((variable, login) -> logins.with(variable,
        new RedactedBody().with("item", login.item().toString()).with("title", login.title())));
      view.with("task", plan.entry().name()).with("agent", plan.agent()).with("helper", plan.helper())
        .with("logins", logins).with("exitCode", plan.exit());
    }
    return view;
  }

  // ---- shared --------------------------------------------------------------------------------------------------------

  private static AuthenticatedSession browser(HttpServletRequest request) {
    RequestOwner.require(request);
    AuthenticatedSession browser = RequestOwner.browserSession(request);
    if (browser == null)
      throw new AgentRunFailure(AGENT_RUN_BROWSER_SESSION_REQUIRED);
    return browser;
  }

  private static UUID id(String text) {
    UUID id = AgentRunRequest.parse(text);
    if (id == null)
      throw new AgentRunFailure(AGENT_RUN_NOT_FOUND);
    return id;
  }

  private static ResponseEntity<Map<String, Object>> taken(String answer, BooleanSupplier change) {
    boolean done;
    try {
      done = change.getAsBoolean();
    } catch (AgentRunFailure refused) {
      throw refused;
    } catch (RuntimeException unavailable) {
      // No SQL, row or key detail leaves this boundary.
      throw new AgentRunFailure(AGENT_RUN_FAILED);
    }
    if (!done)
      throw new AgentRunFailure(AGENT_RUN_NOT_FOUND);
    return noStore(Map.of(answer, true));
  }

  private static void stored(HttpServletRequest request) {
    request.setAttribute(SecurityEventFilter.STORED, Boolean.TRUE);
  }

  /** {@code name} is missing when it can't be opened; such a helper can only be removed. */
  private static Map<String, Object> view(Helpers.Listed helper) {
    return new RedactedBody().with("id", helper.id().toString()).with("name", helper.name())
      .with("state", helper.startedAt() == null ? "STOPPED" : helper.waitingForCode() ? "WAITING_FOR_CODE" : "STARTED")
      .with("startedAt", text(helper.startedAt())).with("expiresAt", text(helper.expiresAt()))
      .with("lastSeenAt", text(helper.lastSeenAt()));
  }

  private static Map<String, Object> view(HelperTasks.Listed task) {
    TaskEntry entry = task.entry();
    var view = new RedactedBody().with("id", task.id().toString()).with("helper", task.helper().toString())
      .with("state", task.state()).with("version", task.version()).with("readable", entry != null)
      .with("reportedAt", text(task.reportedAt())).with("allowedAt", text(task.allowedAt()));
    if (entry != null) {
      var logins = new RedactedBody();
      task.logins().forEach((variable, item) -> logins.with(variable, item.toString()));
      view.with("name", entry.name()).with("program", entry.program()).with("arguments", entry.arguments())
        .with("folder", entry.folder()).with("secrets", entry.secrets()).with("watch", entry.watch())
        .with("minutes", entry.minutes()).with("logins", logins);
    }
    return view;
  }

  private static String text(Object value) {
    return value == null ? null : value.toString();
  }

  private static ResponseEntity<Map<String, Object>> noStore(Map<String, Object> body) {
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
  }

  @ExceptionHandler(AgentRunFailure.class)
  ResponseEntity<Map<String, Object>> failure(AgentRunFailure failure) {
    return ResponseEntity.status(failure.code().status()).cacheControl(CacheControl.noStore())
      .body(Map.of("error", failure.code().name()));
  }
}
