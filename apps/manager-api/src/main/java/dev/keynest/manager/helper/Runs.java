package dev.keynest.manager.helper;

import dev.keynest.manager.helper.Confirmable.Refusal;
import dev.keynest.manager.helper.HelperRows.Ask;
import dev.keynest.manager.helper.HelperRows.Run;
import dev.keynest.manager.helper.HelperRows.RunState;
import dev.keynest.manager.helper.HelperRows.Session;
import dev.keynest.manager.helper.HelperRows.SessionKind;
import dev.keynest.manager.helper.HelperRows.Task;
import dev.keynest.manager.helper.HelperRows.TaskState;
import dev.keynest.manager.keyring.DataKeyWrapFailure;
import dev.keynest.manager.security.SecurityEventLogger;
import dev.keynest.manager.security.SecurityEventLogger.Action;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The states of a run (ADR-0047 §5): asked for, waiting, approved, running, and its ends. Every change is made under the
 * owner's lock, and each operation first ends the runs that don't fit any more ({@link #settle}), so an ending and a
 * pick-up at the same moment have an order: either the ending is first and nothing is handed over, or the other way round
 * and the record says so. The secrets go out once, in the transaction that moves the run to RUNNING. Whether the
 * agent's connection and the chosen logins still are what they were is the caller's to check, because this package sits
 * below both.
 */
@Service
public class Runs {
  public static final Duration REQUEST_LASTS = Duration.ofMinutes(10);
  public static final Duration APPROVAL_LASTS = Duration.ofMinutes(2);
  /** Without a word from the helper for this long, what waits for it is withdrawn. */
  public static final Duration HELPER_SILENT = Duration.ofSeconds(60);
  /** How long after a task's own minutes Keynest waits to hear how it ended. */
  static final Duration REPORT_GRACE = Duration.ofMinutes(2);
  static final int WAITING_PER_OWNER = 3;
  static final int REQUESTS_AN_HOUR = 10;
  static final int REFUSED_IN_A_ROW = 3;
  /** How many ended runs an owner is shown. */
  static final int LISTED = 100;

  private static final Logger LOG = LoggerFactory.getLogger(Runs.class);

  /**
   * Why an agent's request made no run. None names anything of the Vault, but an allowed task whose login is gone is no
   * such task, so an agent that knew the task can guess that much.
   */
  public enum Refused {
    NOT_ALLOWED_TO_ASK, NO_SUCH_TASK, HELPER_NOT_RUNNING, ANOTHER_REQUEST_WAITS, TOO_MANY_REQUESTS
  }

  /** A run as its owner or its agent sees it. {@code plan} is {@code null} when its row can't be opened. */
  public record Seen(UUID id, UUID connection, UUID helper, String state, long version, Instant askedAt, Instant endsAt,
    Instant approvedAt, Instant releasedAt, Instant endedAt, RunPlan plan) {
    private static Seen of(Run row, RunPlan plan) {
      return new Seen(row.id(), row.connection(), row.helper(), row.state().name(), row.version(), row.askedAt(),
        row.endsAt(), row.approvedAt(), row.releasedAt(), row.endedAt(), plan);
    }

    @Override
    public String toString() {
      return "SeenRun[" + id + "]";
    }
  }

  /** Either why there is no run, or the run. */
  public record Asked(Refused refused, Seen run) {
  }

  /** Who asks: a connected agent as its owner knows it. */
  public record Agent(UUID owner, UUID connection, String name, Instant connectedAt) {
    @Override
    public String toString() {
      return "AskingAgent[" + connection + "]";
    }
  }

  /** What a helper should do now: report the files of some runs, and pick one up. */
  public record Work(Map<UUID, String> check, Map<UUID, String> ready) {
    public Work {
      // In the order of the requests.
      check = Collections.unmodifiableMap(new LinkedHashMap<>(check));
      ready = Collections.unmodifiableMap(new LinkedHashMap<>(ready));
    }

    @Override
    public String toString() {
      return "HelperWork[redacted]";
    }
  }

  /** What became of a helper's step. {@code NOT_NOW} changed nothing. */
  public enum Step {
    DONE, WITHDRAWN, NOT_NOW
  }

  /** {@code secrets} by variable, only when the run was handed over. */
  public record Release(Step step, Map<String, String> secrets) {
    public Release {
      secrets = Map.copyOf(secrets);
    }

    @Override
    public String toString() {
      return "Release[" + step + "]";
    }
  }

  private final HelperStore store;
  private final HelperSeals seals;
  private final SecurityEventLogger events;
  private final Clock clock;
  private final TransactionTemplate transaction;

  Runs(HelperStore store, HelperSeals seals, SecurityEventLogger events, Clock clock,
    PlatformTransactionManager transactions) {
    this.store = store;
    this.seals = seals;
    this.events = events;
    this.clock = clock;
    transaction = new TransactionTemplate(transactions);
    transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    transaction.setTimeout(10);
  }

  /** Does {@code work} in one transaction under the owner's lock; empty when the owner is gone or may not sign in. */
  public <T> Optional<T> forOwner(UUID owner, Supplier<T> work) {
    return Optional.ofNullable(transaction.execute(status -> {
      if (!store.lockEligibleOwner(owner))
        return null;
      settle(owner);
      return work.get();
    }));
  }

  // ---- what doesn't fit any more -------------------------------------------------------------------------------------

  /** Ends every open run of the owner whose time is over or whose helper, task or permission isn't what it was. */
  @Transactional(propagation = Propagation.MANDATORY)
  public void settle(UUID owner) {
    List<Run> open = store.openRuns(owner);
    for (Run row : open) {
      RunPlan plan = seals.plan(row).orElse(null);
      if (plan == null) {
        // Not a row that Keynest sealed: it is no run.
        store.delete(row);
        continue;
      }
      RunState end = over(row, plan, clock.instant());
      // The owner could not answer while the helper had another run, so it isn't their silence.
      if (end == RunState.EXPIRED && row.state() == RunState.WAITING && taken(open, row))
        end = RunState.WITHDRAWN;
      if (end != null)
        end(row, plan, end);
    }
  }

  /** Another run was handed to the same helper or is approved for it, so this one can't be approved. */
  private static boolean taken(List<Run> open, Run row) {
    return open.stream().anyMatch(one -> !one.id().equals(row.id()) && one.helper().equals(row.helper())
      && (one.state() == RunState.RUNNING || one.state() == RunState.APPROVED));
  }

  private RunState over(Run row, RunPlan plan, Instant now) {
    Session session = store.session(row.owner(), row.helper())
      .filter(one -> one.kind() == SessionKind.SESSION && one.expiresAt().isAfter(now))
      .filter(one -> HexFormat.of().formatHex(one.digest()).equals(plan.session())).filter(seals::genuine).orElse(null);
    if (!row.state().waits())
      return session == null || !row.endsAt().isAfter(now) ? RunState.UNKNOWN : null;
    if (session == null || !running(session, plan.entry(), now) || !allowed(row, plan)
      || store.ask(row.owner(), row.connection(), now).filter(seals::genuine).isEmpty())
      return RunState.WITHDRAWN;
    if (row.endsAt().isAfter(now))
      return null;
    // The owner could never answer a request whose files weren't reported.
    return row.state() == RunState.ASKED ? RunState.WITHDRAWN : RunState.EXPIRED;
  }

  /** The helper asked for work within the last minute, and its session lasts longer than the task may take. */
  private static boolean running(Session session, TaskEntry entry, Instant now) {
    return session.lastSeenAt() != null && session.lastSeenAt().plus(HELPER_SILENT).isAfter(now)
      && session.expiresAt().isAfter(now.plus(Duration.ofMinutes(entry.minutes())));
  }

  private boolean allowed(Run row, RunPlan plan) {
    return store.task(row.owner(), row.task())
      .filter(task -> task.state() == TaskState.ALLOWED && task.version() == plan.taskVersion()
        && task.helper().equals(row.helper()))
      .flatMap(seals::details).filter(known -> known.entry().equals(plan.entry()) && plan.logins().entrySet().stream()
        .allMatch(one -> one.getValue().item().equals(known.logins().get(one.getKey()))))
      .isPresent();
  }

  /** Withdraws the owner's requests that haven't started and that {@code which} names. */
  @Transactional(propagation = Propagation.MANDATORY)
  public void withdraw(UUID owner, Predicate<Seen> which) {
    for (Run row : store.openRuns(owner))
      if (row.state().waits() && which.test(seen(row)))
        endSurely(row, RunState.WITHDRAWN);
  }

  /** A helper's session ended, whatever ended it: what waited is withdrawn, and how a started run ended is unknown. */
  void ended(Session session) {
    for (Run row : store.openRuns(session.owner()))
      if (row.helper().equals(session.helper()))
        endSurely(row, row.state().waits() ? RunState.WITHDRAWN : RunState.UNKNOWN);
  }

  /** For an ending that must not fail because a key isn't there: the row goes then, and the event stays. */
  private void endSurely(Run row, RunState end) {
    RunPlan plan;
    try {
      plan = seals.plan(row).orElse(null);
      if (plan != null) {
        end(row, plan, end);
        return;
      }
    } catch (HelperSeals.Unavailable | DataKeyWrapFailure unavailable) {
      // Below.
    }
    if (store.delete(row) && end == RunState.UNKNOWN)
      record(Action.AGENT_RUN_END, 0, row);
  }

  private void end(Run row, RunPlan plan, RunState end) {
    write(row, row.in(end, null, row.approvedAt(), row.releasedAt(), now()), plan);
    if (end == RunState.UNKNOWN)
      record(Action.AGENT_RUN_END, 0, row);
    if ((end == RunState.DECLINED || end == RunState.EXPIRED) && row.approvedAt() == null)
      stopAskingAfterThree(row);
  }

  /** ADR-0047 §3: after three requests in a row without a yes the agent may not ask until the owner lets it again. */
  private void stopAskingAfterThree(Run row) {
    Ask ask = store.ask(row.owner(), row.connection(), clock.instant()).orElse(null);
    if (ask != null
      && store.refusedInARow(row.owner(), row.connection(), ask.allowedAt(), REFUSED_IN_A_ROW) == REFUSED_IN_A_ROW)
      store.deleteAsk(row.owner(), row.connection());
  }

  // ---- the agent's side ----------------------------------------------------------------------------------------------

  /**
   * An agent asks for one run of the task it names. Asking again while that request waits gives the same run. {@code
   * logins} gives what it can of the chosen items as they are now.
   */
  @Transactional(propagation = Propagation.MANDATORY)
  public Asked ask(Agent agent, String name, String address,
    Function<Collection<UUID>, Map<UUID, RunPlan.Login>> logins) {
    Instant now = now();
    UUID owner = agent.owner();
    if (!mayAsk(owner, agent.connection()))
      return refused(Refused.NOT_ALLOWED_TO_ASK);
    Task task = null;
    TaskDetails known = null;
    for (Task one : store.tasks(owner)) {
      TaskDetails details = one.state() == TaskState.ALLOWED ? seals.details(one).orElse(null) : null;
      if (details != null && details.entry().name().equals(name)) {
        task = one;
        known = details;
      }
    }
    if (task == null)
      return refused(Refused.NO_SUCH_TASK);
    List<Run> waiting = store.openRuns(owner).stream().filter(one -> one.state().waits()).toList();
    for (Run one : waiting)
      if (one.connection().equals(agent.connection()))
        return one.task().equals(task.id())
          ? new Asked(null, Seen.of(one, seals.plan(one).orElse(null)))
          : refused(Refused.ANOTHER_REQUEST_WAITS);
    if (waiting.size() >= WAITING_PER_OWNER)
      return refused(Refused.ANOTHER_REQUEST_WAITS);
    TaskEntry entry = known.entry();
    Session session = store.session(owner, task.helper())
      .filter(one -> one.kind() == SessionKind.SESSION && running(one, entry, now)).filter(seals::genuine).orElse(null);
    String helper = store.helper(owner, task.helper()).flatMap(seals::name).orElse(null);
    if (session == null || helper == null)
      return refused(Refused.HELPER_NOT_RUNNING);
    if (store.asked(owner, agent.connection(), now.minus(Duration.ofHours(1))) >= REQUESTS_AN_HOUR)
      return refused(Refused.TOO_MANY_REQUESTS);
    Map<UUID, RunPlan.Login> items = logins.apply(known.logins().values());
    // A chosen login is gone: the owner has to allow the task again.
    if (!items.keySet().containsAll(known.logins().values()))
      return refused(Refused.NO_SUCH_TASK);
    Map<String, RunPlan.Login> chosen = new java.util.TreeMap<>();
    known.logins().forEach((variable, item) -> chosen.put(variable, items.get(item)));
    RunPlan plan = new RunPlan(address, task.id(), task.version(), HexFormat.of().formatHex(session.digest()), entry,
      chosen, null, agent.name(), agent.connectedAt(), helper, session.startedAt(), null);
    Run made = seals.seal(new Run(UUID.randomUUID(), owner, agent.connection(), task.helper(), task.id(),
      RunState.ASKED, null, 1, now, now.plus(REQUEST_LASTS), null, null, null), plan);
    store.insert(made);
    record(Action.AGENT_RUN_REQUEST, 200, made);
    return new Asked(null, Seen.of(made, plan));
  }

  private static Asked refused(Refused why) {
    return new Asked(why, null);
  }

  /** Whether the owner lets this connected agent ask now. */
  @Transactional(propagation = Propagation.MANDATORY)
  public boolean mayAsk(UUID owner, UUID connection) {
    return store.ask(owner, connection, clock.instant()).filter(seals::genuine).isPresent();
  }

  /** A run of this connection; another one's is no such run. */
  @Transactional(propagation = Propagation.MANDATORY)
  public Optional<Seen> ofConnection(UUID owner, UUID connection, UUID id) {
    return store.run(owner, id).filter(row -> row.connection().equals(connection)).map(this::seen)
      .filter(run -> run.plan() != null);
  }

  // ---- the owner's side ----------------------------------------------------------------------------------------------

  /** The open runs, the oldest first. */
  @Transactional(propagation = Propagation.MANDATORY)
  public List<Seen> open(UUID owner) {
    return store.openRuns(owner).stream().map(this::seen).toList();
  }

  /** The latest ended runs, the newest first. */
  @Transactional(propagation = Propagation.MANDATORY)
  public List<Seen> ended(UUID owner) {
    return store.endedRuns(owner, LISTED).stream().map(this::seen).toList();
  }

  /** The run that the owner approved last before this one of the same task, if its record can be read. */
  @Transactional(propagation = Propagation.MANDATORY)
  public Optional<Seen> approvedBefore(UUID owner, Seen run) {
    return store.lastApproved(owner, run.plan().task(), run.id()).map(this::seen).filter(one -> one.plan() != null);
  }

  /** Approving the run as the owner was shown it, {@code version} naming that. The passkey confirms the whole plan. */
  @Transactional(propagation = Propagation.MANDATORY)
  public Confirmable<Instant> approve(UUID owner, UUID id, long version) {
    Run row = store.run(owner, id).orElse(null);
    RunPlan plan = row == null ? null : seals.plan(row).orElse(null);
    if (plan == null)
      return Confirmable.refused(Refusal.NOT_FOUND);
    if (row.state() == RunState.ASKED)
      return Confirmable.refused(Refusal.NOT_YET);
    if (row.state() != RunState.WAITING)
      return Confirmable.refused(Refusal.OVER);
    if (row.version() != version)
      return Confirmable.refused(Refusal.CHANGED);
    if (taken(store.openRuns(owner), row))
      return Confirmable.refused(Refusal.BUSY);
    String content = new StepContent("run").with(id).with(row.connection()).with(row.helper()).with(version)
      .with(plan.toBytes()).digest();
    return new Confirmable<>(null, content, () -> {
      Instant now = now();
      Run approved = row.in(RunState.APPROVED, now.plus(APPROVAL_LASTS), now, null, null);
      write(row, approved, plan);
      record(Action.AGENT_RUN_APPROVE, 200, row);
      return approved.endsAt();
    });
  }

  /** One that hasn't started, also when it was approved already. {@code null} when the owner has no such run. */
  @Transactional(propagation = Propagation.MANDATORY)
  public Step decline(UUID owner, UUID id) {
    Run row = store.run(owner, id).orElse(null);
    RunPlan plan = row == null ? null : seals.plan(row).orElse(null);
    if (plan == null)
      return null;
    if (!row.state().waits())
      return Step.NOT_NOW;
    end(row, plan, RunState.DECLINED);
    record(Action.AGENT_RUN_DECLINE, 200, row);
    return Step.DONE;
  }

  // ---- the helper's side ---------------------------------------------------------------------------------------------

  /** What waits for this helper, by run with the task's name. */
  @Transactional(propagation = Propagation.MANDATORY)
  public Work work(Helpers.Caller helper) {
    Map<UUID, String> check = new LinkedHashMap<>();
    Map<UUID, String> ready = new LinkedHashMap<>();
    boolean busy = busy(helper.owner(), helper.helper());
    for (Run row : store.openRuns(helper.owner())) {
      if (!row.helper().equals(helper.helper()) || !row.state().waits() || row.state() == RunState.WAITING)
        continue;
      String task = seals.plan(row).orElseThrow(HelperSeals.Unavailable::new).entry().name();
      if (row.state() == RunState.ASKED)
        check.put(row.id(), task);
      else if (!busy && ready.isEmpty())
        ready.put(row.id(), task);
    }
    return new Work(check, ready);
  }

  /** The helper's first look at the files: with them the plan is complete, and the owner can approve it. */
  @Transactional(propagation = Propagation.MANDATORY)
  public Step checked(Helpers.Caller helper, UUID id, FoundFiles found) {
    Run row = mine(helper, id, RunState.ASKED).orElse(null);
    if (row == null)
      return Step.NOT_NOW;
    RunPlan plan = seals.plan(row).orElseThrow(HelperSeals.Unavailable::new);
    if (!found.entry().equals(plan.entry())) {
      end(row, plan, RunState.WITHDRAWN);
      return Step.WITHDRAWN;
    }
    write(row, row.in(RunState.WAITING, row.endsAt(), null, null, null), plan.with(found));
    return Step.DONE;
  }

  /**
   * Hands over the secrets of an approved run, once. {@code found} is the helper's look at the files just before, and it
   * must be what the owner approved. {@code open} gives the secret of each variable, or nothing when a login isn't what it
   * was.
   */
  @Transactional(propagation = Propagation.MANDATORY)
  public Release release(Helpers.Caller helper, UUID id, FoundFiles found,
    Function<RunPlan, Optional<Map<String, String>>> open) {
    Run row = mine(helper, id, RunState.APPROVED).orElse(null);
    if (row == null || busy(helper.owner(), helper.helper()))
      return new Release(Step.NOT_NOW, Map.of());
    RunPlan plan = seals.plan(row).orElseThrow(HelperSeals.Unavailable::new);
    Map<String, String> secrets = found.equals(plan.files()) ? open.apply(plan).orElse(null) : null;
    if (secrets == null || !secrets.keySet().equals(plan.logins().keySet())) {
      end(row, plan, RunState.WITHDRAWN);
      return new Release(Step.WITHDRAWN, Map.of());
    }
    Instant now = now();
    Instant latest = now.plus(Duration.ofMinutes(plan.entry().minutes())).plus(REPORT_GRACE);
    write(row, row.in(RunState.RUNNING, latest, row.approvedAt(), now, null), plan);
    record(Action.AGENT_RUN_RELEASE, 200, row);
    return new Release(Step.DONE, secrets);
  }

  /**
   * The helper says how its run ended: with an exit code, or that the command never started. Answers with the state the
   * run has now, so saying it twice does no harm; empty when this helper has no such run that was handed over.
   */
  @Transactional(propagation = Propagation.MANDATORY)
  public Optional<String> finished(Helpers.Caller helper, UUID id, boolean started, Integer exit) {
    Run row = store.run(helper.owner(), id)
      .filter(one -> one.helper().equals(helper.helper()) && one.releasedAt() != null).orElse(null);
    if (row == null)
      return Optional.empty();
    if (row.state() != RunState.RUNNING)
      return Optional.of(row.state().name());
    RunPlan plan = seals.plan(row).orElseThrow(HelperSeals.Unavailable::new);
    RunState end = started ? RunState.FINISHED : RunState.NOT_STARTED;
    // Only the codes that every system has: a command could say more with a larger one (ADR-0047 §3).
    Integer code = started && exit != null && exit >= 0 && exit <= 255 ? exit : null;
    end(row, plan.ended(code), end);
    record(Action.AGENT_RUN_END, 200, row);
    return Optional.of(end.name());
  }

  // ---- shared --------------------------------------------------------------------------------------------------------

  private Optional<Run> mine(Helpers.Caller helper, UUID id, RunState state) {
    return store.run(helper.owner(), id).filter(row -> row.helper().equals(helper.helper()) && row.state() == state);
  }

  /** One run at a time on a helper. */
  private boolean busy(UUID owner, UUID helper) {
    return store.openRuns(owner).stream()
      .anyMatch(row -> row.helper().equals(helper) && row.state() == RunState.RUNNING);
  }

  private Seen seen(Run row) {
    try {
      return Seen.of(row, seals.plan(row).orElse(null));
    } catch (HelperSeals.Unavailable unopened) {
      return Seen.of(row, null);
    }
  }

  private void write(Run from, Run next, RunPlan plan) {
    if (!store.update(seals.seal(next, plan), from.version()))
      throw new IllegalStateException("agent run changed under its owner's lock");
  }

  /** In the transaction of the step, so without its record the step doesn't happen. */
  private void record(Action action, int status, Run row) {
    events.recordAgentRun(action, status, row.owner(), row.connection(), row.id());
  }

  private Instant now() {
    return clock.instant().truncatedTo(ChronoUnit.MICROS);
  }

  /**
   * For the clean-up job: nobody has to ask for a run to end. An owner whose key isn't there keeps no other waiting, and
   * their own runs still end with their time.
   */
  void settleAll() {
    int failed = 0;
    for (UUID owner : store.ownersWithOpenRuns())
      try {
        transaction.executeWithoutResult(status -> {
          if (store.lockOwner(owner))
            settle(owner);
        });
      } catch (HelperSeals.Unavailable | DataKeyWrapFailure unavailable) {
        // Never log the cause: it may name envelope details.
        failed++;
        endWhatIsOver(owner);
      } catch (RuntimeException other) {
        failed++;
      }
    if (failed > 0)
      LOG.warn("The open agent runs of {} owners could not be checked; the next run will retry.", failed);
  }

  private void endWhatIsOver(UUID owner) {
    try {
      transaction.executeWithoutResult(status -> {
        if (!store.lockOwner(owner))
          return;
        Instant now = clock.instant();
        store.openRuns(owner).stream().filter(row -> !row.endsAt().isAfter(now))
          .forEach(row -> endSurely(row, row.state().waits() ? RunState.WITHDRAWN : RunState.UNKNOWN));
      });
    } catch (RuntimeException unavailable) {
      // Counted by the caller; the next clean-up tries again.
    }
  }

  /** With the switch off every open run ends; one whose key isn't there goes. Returns how many there were. */
  int endEverything() {
    int ended = 0;
    for (UUID owner : store.ownersWithOpenRuns()) {
      Integer open = null;
      try {
        open = transaction.execute(status -> endAll(owner));
      } catch (RuntimeException unavailable) {
        // Never log the cause: it may name envelope details.
      }
      Integer gone = open != null ? open : transaction.execute(status -> store.deleteOpenRuns(owner));
      ended += gone == null ? 0 : gone;
    }
    return ended;
  }

  private int endAll(UUID owner) {
    if (!store.lockOwner(owner))
      return 0;
    List<Run> open = new ArrayList<>(store.openRuns(owner));
    open.forEach(row -> endSurely(row, row.state().waits() ? RunState.WITHDRAWN : RunState.UNKNOWN));
    return open.size();
  }
}
