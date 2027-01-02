package dev.keynest.manager.agentrun;

import dev.keynest.manager.agent.AgentAnswers;
import dev.keynest.manager.agent.AgentConnections;
import dev.keynest.manager.agentrun.AgentRunFailure.Code;
import dev.keynest.manager.auth.AuthenticatedSession;
import dev.keynest.manager.auth.OwnerSessionProof;
import dev.keynest.manager.auth.SessionTransport;
import dev.keynest.manager.auth.secondfactor.SecondFactorFailure;
import dev.keynest.manager.auth.secondfactor.SecondFactorService;
import dev.keynest.manager.auth.secondfactor.SecondFactorService.ExactResult;
import dev.keynest.manager.auth.secondfactor.SecondFactorService.ExactStep;
import dev.keynest.manager.auth.secondfactor.SecondFactorService.ExactVerdict;
import dev.keynest.manager.helper.AskPermissions;
import dev.keynest.manager.helper.Confirmable;
import dev.keynest.manager.helper.HelperTasks;
import dev.keynest.manager.helper.Helpers;
import dev.keynest.manager.keyring.VaultKeys;
import dev.keynest.manager.vault.VaultRunItems;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * The four steps of agent runs that give access (ADR-0047 §4): starting a helper, allowing a task, letting an agent ask,
 * and approving a run. Each takes a browser session and a passkey made for exactly what the owner was shown, with the person
 * checked; no password, code or recovery code is taken. What the passkey confirms is worked out again from the database
 * when the answer comes, so a challenge never confirms anything else. Wrong answers count together with those of
 * approving an agent.
 */
@Service
public class AgentRunSteps {
  /** What a step gives access to, as the page asked for it. */
  public sealed interface Step<T> {
    ExactStep kind();
  }

  /** {@code helper} is {@code null} for a new helper called {@code name}. */
  public record StartHelper(UUID helper, String name) implements Step<Helpers.StartCode> {
    @Override
    public ExactStep kind() {
      return ExactStep.START_HELPER;
    }

    @Override
    public String toString() {
      return "StartHelper[redacted]";
    }
  }

  /** {@code version} names the entry as the owner was shown it. */
  public record AllowTask(UUID task, long version, Map<String, UUID> logins) implements Step<Instant> {
    public AllowTask {
      logins = Map.copyOf(logins);
    }

    @Override
    public ExactStep kind() {
      return ExactStep.ALLOW_TASK;
    }

    @Override
    public String toString() {
      return "AllowTask[redacted]";
    }
  }

  public record LetAsk(UUID connection, int days) implements Step<AskPermissions.Period> {
    @Override
    public ExactStep kind() {
      return ExactStep.LET_AGENT_ASK;
    }
  }

  /** {@code version} names the plan as the owner was shown it. Gives when the approval ends. */
  public record ApproveRun(UUID run, long version) implements Step<Instant> {
    @Override
    public ExactStep kind() {
      return ExactStep.APPROVE_RUN;
    }
  }

  private final Helpers helpers;
  private final HelperTasks tasks;
  private final AgentRuns runs;
  private final AskPermissions asking;
  private final AgentConnections agents;
  private final AgentAnswers answers;
  private final VaultRunItems items;
  private final VaultKeys keys;
  private final OwnerSessionProof proof;
  private final SecondFactorService secondFactors;

  AgentRunSteps(Helpers helpers, HelperTasks tasks, AgentRuns runs, AskPermissions asking, AgentConnections agents,
    AgentAnswers answers, VaultRunItems items, VaultKeys keys, OwnerSessionProof proof,
    SecondFactorService secondFactors) {
    this.helpers = helpers;
    this.tasks = tasks;
    this.runs = runs;
    this.asking = asking;
    this.agents = agents;
    this.answers = answers;
    this.items = items;
    this.keys = keys;
    this.proof = proof;
    this.secondFactors = secondFactors;
  }

  /** Passkey request options for exactly this step. */
  public Map<String, Object> options(AuthenticatedSession session, Step<?> step) {
    requireMaySetUp(session);
    var refusal = new AtomicReference<Code>();
    Map<String, Object> options;
    try {
      options = secondFactors.askForExactly(session.ownerId(), session.digest(), step.kind(), current(session), () -> {
        Prepared<?> prepared = prepare(session.ownerId(), step);
        refusal.set(prepared.refusal());
        return prepared.content();
      });
    } catch (SecondFactorFailure refused) {
      throw mapped(refused);
    }
    if (options == null)
      throw new AgentRunFailure(refusal.get() == null ? Code.AGENT_RUN_FAILED : refusal.get());
    return options;
  }

  /** Takes the step when {@code passkey} answers a challenge that was made for exactly it. */
  public <T> T confirm(AuthenticatedSession session, Step<T> step, String passkey) {
    requireMaySetUp(session);
    if (passkey == null || passkey.isEmpty())
      throw new AgentRunFailure(Code.AGENT_RUN_INVALID_REQUEST);
    UUID owner = session.ownerId();
    Runnable check = current(session);
    boolean takeBack = false;
    try {
      if (!reserve(owner))
        throw new AgentRunFailure(Code.AGENT_RUN_CLOSED);
      takeBack = true;
      var ready = new AtomicReference<Prepared<T>>();
      ExactResult<T> result = secondFactors.confirmExactly(owner, session.digest(), step.kind(), passkey, check, () -> {
        ready.set(prepare(owner, step));
        return ready.get().content();
      }, () -> {
        answers.clear(owner);
        return ready.get().step().get();
      });
      // A right answer set the count back to zero in its own transaction; a wrong one stays counted.
      takeBack = result.verdict() != ExactVerdict.CONFIRMED && result.verdict() != ExactVerdict.WRONG;
      return switch (result.verdict()) {
        case CONFIRMED -> result.done();
        case WRONG -> throw new AgentRunFailure(Code.AGENT_RUN_PASSKEY_INCORRECT);
        case PERSON_NOT_CHECKED -> throw new AgentRunFailure(Code.AGENT_RUN_PERSON_NOT_CHECKED);
        case NOT_NOW -> throw new AgentRunFailure(ready.get().refusal());
      };
    } catch (SecondFactorFailure refused) {
      throw mapped(refused);
    } finally {
      if (takeBack)
        release(owner);
    }
  }

  // ---- what each step is ---------------------------------------------------------------------------------------------

  /** Under the owner lock: why the step can't be taken, or its exact content and the step itself. */
  private record Prepared<T>(Code refusal, String content, Supplier<T> step) {
    private static <T> Prepared<T> refused(Code refusal) {
      return new Prepared<>(refusal, null, null);
    }

    private static <T> Prepared<T> of(Confirmable<T> one) {
      return one.refusal() == null ? new Prepared<>(null, one.content(), one.step()) : refused(switch (one.refusal()) {
        case INVALID -> Code.AGENT_RUN_INVALID_REQUEST;
        case NOT_FOUND -> Code.AGENT_RUN_NOT_FOUND;
        case NAME_TAKEN -> Code.AGENT_RUN_NAME_TAKEN;
        case TOO_MANY -> Code.AGENT_RUN_TOO_MANY_HELPERS;
        case CHANGED -> Code.AGENT_RUN_TASK_CHANGED;
        case NOT_YET -> Code.AGENT_RUN_STILL_CHECKING;
        case OVER -> Code.AGENT_RUN_OVER;
        case BUSY -> Code.AGENT_RUN_HELPER_BUSY;
        case ALLOWED_ELSEWHERE -> Code.AGENT_RUN_ALLOWED_ELSEWHERE;
      });
    }
  }

  /** Each step is matched with its own result type, which the compiler can't follow through the generic interface. */
  @SuppressWarnings("unchecked")
  private <T> Prepared<T> prepare(UUID owner, Step<T> step) {
    return (Prepared<T>) switch (step) {
      case StartHelper start -> Prepared.of(helpers.start(owner, start.helper(), start.name()));
      case AllowTask allow -> allow(owner, allow);
      case ApproveRun approve -> approve(owner, approve);
      case LetAsk ask -> agents.onThisComputer(owner).stream().filter(one -> one.id().equals(ask.connection()))
        .findFirst().map(one -> Prepared.of(asking.allow(owner, one.id(), one.name(), one.expiresAt(), ask.days())))
        .orElseGet(() -> Prepared.refused(Code.AGENT_RUN_NOT_FOUND));
    };
  }

  private Prepared<Instant> approve(UUID owner, ApproveRun approve) {
    Prepared<Instant> prepared = Prepared.of(runs.approval(owner, approve.run(), approve.version()));
    return prepared.refusal() == Code.AGENT_RUN_TASK_CHANGED ? Prepared.refused(Code.AGENT_RUN_CHANGED) : prepared;
  }

  private Prepared<Instant> allow(UUID owner, AllowTask allow) {
    Prepared<Instant> prepared = Prepared.of(tasks.allow(owner, allow.task(), allow.version(), allow.logins()));
    if (prepared.refusal() == null && !items.refusedForTask(owner, allow.logins().values()).isEmpty())
      return Prepared.refused(Code.AGENT_RUN_LOGIN_REFUSED);
    return prepared;
  }

  // ---- who may take one ----------------------------------------------------------------------------------------------

  private void requireMaySetUp(AuthenticatedSession session) {
    if (session == null || session.transport() != SessionTransport.BROWSER_COOKIE)
      throw new AgentRunFailure(Code.AGENT_RUN_BROWSER_SESSION_REQUIRED);
    if (keys.keyringEnabled() && !keys.dataKeyWrites())
      throw new AgentRunFailure(Code.AGENT_RUN_CUSTODY_NOT_READY);
    if (keys.writesUnderDemoKey())
      throw new AgentRunFailure(Code.AGENT_RUN_DEMO_KEY);
  }

  /** The check that the session, and the password it was made with, are still current inside the step's transaction. */
  private Runnable current(AuthenticatedSession session) {
    String verified;
    try {
      verified = proof.readCurrentHash(session);
    } catch (ResponseStatusException refused) {
      throw new AgentRunFailure(
        refused.getStatusCode().value() == 401 ? Code.AGENT_RUN_SESSION_ENDED : Code.AGENT_RUN_FAILED);
    } catch (RuntimeException unavailable) {
      throw new AgentRunFailure(Code.AGENT_RUN_FAILED);
    }
    return () -> {
      if (!proof.current(session, verified))
        throw new SecondFactorFailure(SecondFactorFailure.Code.SECOND_FACTOR_SESSION_REQUIRED);
    };
  }

  private static AgentRunFailure mapped(SecondFactorFailure refused) {
    return new AgentRunFailure(switch (refused.code()) {
      case SECOND_FACTOR_SESSION_REQUIRED -> Code.AGENT_RUN_SESSION_ENDED;
      case SECOND_FACTOR_NOT_ON, PASSKEY_NONE -> Code.AGENT_RUN_PASSKEY_NEEDED;
      default -> Code.AGENT_RUN_FAILED;
    });
  }

  private boolean reserve(UUID owner) {
    try {
      return answers.reserve(owner);
    } catch (RuntimeException unavailable) {
      throw new AgentRunFailure(Code.AGENT_RUN_FAILED);
    }
  }

  private void release(UUID owner) {
    try {
      answers.release(owner);
    } catch (RuntimeException unavailable) {
      // The answer stays counted, which is the safe side; the next right answer or sign-in clears it.
    }
  }
}
