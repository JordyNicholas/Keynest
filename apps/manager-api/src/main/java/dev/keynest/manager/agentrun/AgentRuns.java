package dev.keynest.manager.agentrun;

import dev.keynest.manager.agent.AgentAddresses;
import dev.keynest.manager.agent.AgentCaller;
import dev.keynest.manager.agent.AgentConnections;
import dev.keynest.manager.agent.AgentConnections.OnThisComputer;
import dev.keynest.manager.agentrun.AgentRunFailure.Code;
import dev.keynest.manager.helper.Confirmable;
import dev.keynest.manager.helper.FoundFiles;
import dev.keynest.manager.helper.Helpers;
import dev.keynest.manager.helper.RunPlan;
import dev.keynest.manager.helper.Runs;
import dev.keynest.manager.helper.Runs.Asked;
import dev.keynest.manager.helper.Runs.Refused;
import dev.keynest.manager.helper.Runs.Release;
import dev.keynest.manager.helper.Runs.Seen;
import dev.keynest.manager.helper.Runs.Step;
import dev.keynest.manager.helper.Runs.Work;
import dev.keynest.manager.vault.VaultRunItems;
import dev.keynest.manager.vault.VaultRunItems.TaskLogin;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Service;

/**
 * One login, one run, one yes (ADR-0047 §3 to §6): a connected agent asks for a task by name, its owner approves exactly
 * the plan that Keynest wrote, and the owner's helper gets the secrets once. {@link Runs} keeps the states. This class adds
 * what lies above it: on every step the agent must still be connected on the owner's computer, and every login still be
 * the one that the plan names. <b>No route leads from an agent to {@link #ask} or {@link #result} yet:</b> that is build
 * step 5.
 */
@Service
public class AgentRuns {
  /** The answer to an agent's request: why there is no run, or the run's ID and state. Nothing of the plan. */
  public record Answer(Refused refused, UUID run, String state, Instant endsAt) {
    private static Answer refused(Refused why) {
      return new Answer(why, null, null, null);
    }
  }

  /**
   * What an agent may learn about its run (ADR-0047 §3). {@code exit} only for a finished one. {@code endsAt} only until it
   * starts, because after that it would tell the task's time limit.
   */
  public record Result(String state, Integer exit, Instant endsAt) {
  }

  /** A run as its owner is shown it, and what changed since the last one of this task that they approved. */
  public record Shown(Seen run, Seen before) {
    /** The watched files whose content isn't what it was then, or that weren't watched then. */
    public List<String> changedFiles() {
      if (before == null || run.plan().files() == null || before.plan().files() == null)
        return List.of();
      Map<String, String> then = before.plan().files().watched();
      List<String> changed = new ArrayList<>();
      run.plan().files().watched().forEach((file, fingerprint) -> {
        if (!fingerprint.equals(then.get(file)))
          changed.add(file);
      });
      return changed;
    }

    public boolean programChanged() {
      return before != null && run.plan().files() != null && before.plan().files() != null
        && !run.plan().files().program().equals(before.plan().files().program());
    }

    @Override
    public String toString() {
      return "ShownRun[" + run.id() + "]";
    }
  }

  public record Listed(List<Shown> open, List<Seen> ended) {
    public Listed {
      open = List.copyOf(open);
      ended = List.copyOf(ended);
    }

    @Override
    public String toString() {
      return "ListedRuns[redacted]";
    }
  }

  private final Runs runs;
  private final Helpers helpers;
  private final AgentConnections agents;
  private final AgentAddresses addresses;
  private final VaultRunItems items;

  AgentRuns(Runs runs, Helpers helpers, AgentConnections agents, AgentAddresses addresses, VaultRunItems items) {
    this.runs = runs;
    this.helpers = helpers;
    this.agents = agents;
    this.addresses = addresses;
    this.items = items;
  }

  // ---- the agent's side ----------------------------------------------------------------------------------------------

  /** The agent asks for one run of the task it names, and can say nothing else. */
  public Answer ask(AgentCaller caller, String task) {
    UUID owner = caller.ownerId();
    return runs.forOwner(owner, () -> {
      OnThisComputer agent = connected(owner, caller.connectionId()).orElse(null);
      if (agent == null)
        return Answer.refused(Refused.NOT_ALLOWED_TO_ASK);
      withdrawWhatChanged(owner);
      Asked asked = runs.ask(new Runs.Agent(owner, agent.id(), agent.name(), agent.approvedAt()), task,
        addresses.issuer(), ids -> planned(owner, ids));
      return asked.refused() != null
        ? Answer.refused(asked.refused())
        : new Answer(null, asked.run().id(), state(asked.run()), asked.run().endsAt());
    }).orElseGet(() -> Answer.refused(Refused.NOT_ALLOWED_TO_ASK));
  }

  /** How the agent's own run stands. Empty for every other run, and when the agent may not ask any more. */
  public Optional<Result> result(AgentCaller caller, UUID run) {
    UUID owner = caller.ownerId();
    return runs.forOwner(owner, () -> {
      if (connected(owner, caller.connectionId()).isEmpty())
        return null;
      withdrawWhatChanged(owner);
      if (!runs.mayAsk(owner, caller.connectionId()))
        return null;
      return runs.ofConnection(owner, caller.connectionId(), run).map(AgentRuns::result).orElse(null);
    });
  }

  private static Result result(Seen run) {
    return new Result(state(run), run.plan().exit(), run.releasedAt() == null ? run.endsAt() : null);
  }

  /** That the files are still being read is between the helper and the owner. */
  private static String state(Seen run) {
    return run.state().equals("ASKED") ? "waiting" : run.state().toLowerCase(Locale.ROOT);
  }

  // ---- the owner's side ----------------------------------------------------------------------------------------------

  /** The owner's open runs, and the latest ended ones as receipts. */
  public Listed list(UUID owner) {
    return runs.forOwner(owner, () -> {
      withdrawWhatChanged(owner);
      List<Shown> open = new ArrayList<>();
      for (Seen run : runs.open(owner))
        if (run.plan() != null)
          open.add(new Shown(run, runs.approvedBefore(owner, run).orElse(null)));
      return new Listed(open, runs.ended(owner));
    }).orElseThrow(() -> new AgentRunFailure(Code.AGENT_RUN_FAILED));
  }

  /** In the transaction that checks the owner's passkey. */
  Confirmable<Instant> approval(UUID owner, UUID run, long version) {
    runs.settle(owner);
    holdConnection(owner, run);
    withdrawWhatChanged(owner);
    return runs.approve(owner, run, version);
  }

  public void decline(UUID owner, UUID run) {
    Step done = runs.forOwner(owner, () -> Optional.ofNullable(runs.decline(owner, run))).flatMap(one -> one)
      .orElseThrow(() -> new AgentRunFailure(Code.AGENT_RUN_NOT_FOUND));
    if (done != Step.DONE)
      throw new AgentRunFailure(Code.AGENT_RUN_OVER);
  }

  // ---- the helper's side ---------------------------------------------------------------------------------------------

  /** What waits for this helper. Empty for a session that doesn't work, as in {@link Helpers#during}. */
  public Optional<Work> work(byte[] session) {
    return helpers.during(session, helper -> {
      withdrawWhatChanged(helper.owner());
      return runs.work(helper);
    });
  }

  public Optional<Step> checked(byte[] session, UUID run, FoundFiles found) {
    return helpers.during(session, helper -> {
      withdrawWhatChanged(helper.owner());
      return runs.checked(helper, run, found);
    });
  }

  /**
   * Hands an approved run its secrets, once (ADR-0047 §5): in one transaction under the owner's lock, everything the
   * owner approved is compared with what there is now, the record is written, the run moves to RUNNING and the secrets
   * are opened. When anything about Keynest itself can't answer, such as the keyring, nothing of that happens.
   */
  public Optional<Release> release(byte[] session, UUID run, FoundFiles found) {
    return helpers.during(session, helper -> {
      holdConnection(helper.owner(), run);
      withdrawWhatChanged(helper.owner());
      return runs.release(helper, run, found, plan -> open(helper.owner(), plan));
    });
  }

  /** The state of the run after the helper said how it ended; an empty inner value when it has no such run. */
  public Optional<Optional<String>> finished(byte[] session, UUID run, boolean started, Integer exit) {
    return helpers.during(session, helper -> runs.finished(helper, run, started, exit));
  }

  // ---- what lies above the states ------------------------------------------------------------------------------------

  private Optional<OnThisComputer> connected(UUID owner, UUID connection) {
    return agents.onThisComputer(owner).stream().filter(one -> one.id().equals(connection)).findFirst();
  }

  /** Disconnecting the agent of this run at the same moment then comes before the step or after it. */
  private void holdConnection(UUID owner, UUID run) {
    runs.open(owner).stream().filter(one -> one.id().equals(run)).forEach(one -> agents.hold(owner, one.connection()));
  }

  /** Withdraws what waits when its agent isn't connected any more, a login isn't what it was, or Keynest moved. */
  private void withdrawWhatChanged(UUID owner) {
    List<Seen> waiting = runs.open(owner).stream().filter(run -> run.releasedAt() == null && run.plan() != null)
      .toList();
    if (waiting.isEmpty())
      return;
    Set<UUID> connected = new HashSet<>();
    agents.onThisComputer(owner).forEach(one -> connected.add(one.id()));
    Set<UUID> ids = new HashSet<>();
    waiting.forEach(run -> run.plan().logins().values().forEach(login -> ids.add(login.item())));
    Map<UUID, RunPlan.Login> now = planned(owner, ids);
    runs.withdraw(owner,
      run -> run.plan() == null || !connected.contains(run.connection())
        || !run.plan().address().equals(addresses.issuer())
        || !run.plan().logins().values().stream().allMatch(login -> login.equals(now.get(login.item()))));
  }

  /** The items a task may have as logins, as they are now; the others are missing. */
  private Map<UUID, RunPlan.Login> planned(UUID owner, Collection<UUID> ids) {
    Map<UUID, RunPlan.Login> planned = new HashMap<>();
    items.forTask(owner, ids).forEach(
      (id, login) -> planned.put(id, new RunPlan.Login(id, login.title(), login.generation(), login.changedAt())));
    return planned;
  }

  /** Empty when any login isn't what the plan says, or can't be opened. */
  private Optional<Map<String, String>> open(UUID owner, RunPlan plan) {
    Map<UUID, TaskLogin> expected = new HashMap<>();
    plan.logins().values().forEach(
      login -> expected.put(login.item(), new TaskLogin(login.title(), login.generation(), login.changedAt())));
    VaultRunItems.Opened opened = items.openForTask(owner, expected);
    if (!opened.unavailable().isEmpty())
      return Optional.empty();
    Map<String, String> secrets = new HashMap<>();
    plan.logins().forEach((variable, login) -> secrets.put(variable, opened.secrets().get(login.item())));
    return Optional.of(secrets);
  }
}
