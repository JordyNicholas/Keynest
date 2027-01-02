package dev.keynest.manager.helper;

import dev.keynest.manager.helper.Confirmable.Refusal;
import dev.keynest.manager.helper.HelperRows.Task;
import dev.keynest.manager.helper.HelperRows.TaskState;
import dev.keynest.manager.security.SecurityEventLogger;
import dev.keynest.manager.security.SecurityEventLogger.Action;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The commands that helpers report from their owners' task files, and which of them the owner allowed with which logins
 * (ADR-0047 §2). Any change to an entry in the file makes its task wait until the owner allows it again. Whether an item
 * may be a task's login is the caller's to check, because this package sits below the Vault.
 */
@Service
public class HelperTasks {
  /** A task as its owner sees it. {@code entry} is {@code null} when its row can't be opened. */
  public record Listed(UUID id, UUID helper, String state, long version, TaskEntry entry, Map<String, UUID> logins,
    Instant reportedAt, Instant allowedAt) {
    public Listed {
      logins = Map.copyOf(logins);
    }

    @Override
    public String toString() {
      return "ListedTask[" + id + "]";
    }
  }

  private final HelperStore store;
  private final HelperSeals seals;
  private final SecurityEventLogger events;
  private final Clock clock;
  private final TransactionTemplate transaction;

  HelperTasks(HelperStore store, HelperSeals seals, SecurityEventLogger events, Clock clock,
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

  // ---- the helper's side ---------------------------------------------------------------------------------------------

  /**
   * Takes the whole list a helper read from its file, in the transaction that checked its session ({@link
   * Helpers#during}). A task that isn't in it any more goes. Returns each name with its state.
   */
  @Transactional(propagation = Propagation.MANDATORY)
  public Map<String, String> report(Helpers.Caller helper, List<TaskEntry> entries) {
    Map<String, Task> before = new HashMap<>();
    Map<UUID, TaskDetails> details = new HashMap<>();
    for (Task row : store.tasks(helper.owner())) {
      if (!row.helper().equals(helper.helper()))
        continue;
      TaskDetails opened = open(row).orElse(null);
      // A row that Keynest didn't seal, or a second one of the same name, allows nothing.
      if (opened == null || before.putIfAbsent(opened.entry().name(), row) != null)
        store.delete(row);
      else
        details.put(row.id(), opened);
    }
    Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
    Map<String, String> states = new LinkedHashMap<>();
    for (TaskEntry entry : entries) {
      Task row = before.remove(entry.name());
      if (row == null) {
        insert(helper, entry, now);
        states.put(entry.name(), TaskState.NEW.name());
        continue;
      }
      TaskDetails known = details.get(row.id());
      if (known.entry().equals(entry)) {
        states.put(entry.name(), row.state().name());
        continue;
      }
      TaskState next = row.state() == TaskState.NEW ? TaskState.NEW : TaskState.CHANGED;
      // The logins fit the old entry only, so the owner chooses them again.
      write(row, next, new TaskDetails(entry, Map.of()), now, null);
      states.put(entry.name(), next.name());
    }
    before.values().forEach(store::delete);
    return states;
  }

  private void insert(Helpers.Caller helper, TaskEntry entry, Instant now) {
    UUID id = UUID.randomUUID();
    byte[] sealed = seals.seal(HelperSeals.Kind.TASK, helper.owner(), id, 1, Task.bound(helper.helper(), TaskState.NEW),
      new TaskDetails(entry, Map.of()).toBytes());
    store.insert(new Task(id, helper.owner(), helper.helper(), TaskState.NEW, sealed, 1, now, null));
  }

  // ---- the owner's side ----------------------------------------------------------------------------------------------

  public List<Listed> list(UUID owner) {
    List<Listed> listed = new ArrayList<>();
    for (Task row : store.tasks(owner)) {
      TaskDetails details = openNow(row);
      listed.add(
        new Listed(row.id(), row.helper(), row.state().name(), row.version(), details == null ? null : details.entry(),
          details == null ? Map.of() : details.logins(), row.reportedAt(), row.allowedAt()));
    }
    return listed;
  }

  /**
   * Allowing the task as the owner was shown it, {@code version} naming that, with a login for each of its variables.
   * The passkey confirms the whole entry, its helper and the logins. An allowed task can be allowed again with other
   * logins.
   */
  @Transactional(propagation = Propagation.MANDATORY)
  public Confirmable<Instant> allow(UUID owner, UUID id, long version, Map<String, UUID> logins) {
    Task row = store.task(owner, id).orElse(null);
    TaskDetails known = row == null ? null : open(row).orElse(null);
    if (known == null)
      return Confirmable.refused(Refusal.NOT_FOUND);
    if (row.version() != version)
      return Confirmable.refused(Refusal.CHANGED);
    if (!TaskDetails.complete(known.entry(), logins))
      return Confirmable.refused(Refusal.INVALID);
    TaskDetails chosen = new TaskDetails(known.entry(), logins);
    for (Task other : store.tasks(owner))
      if (!other.helper().equals(row.helper()) && other.state() == TaskState.ALLOWED
        && open(other).filter(one -> one.entry().name().equals(known.entry().name())).isPresent())
        return Confirmable.refused(Refusal.ALLOWED_ELSEWHERE);
    String content = new StepContent("task").with(id).with(row.helper()).with(version).with(chosen.toBytes()).digest();
    return new Confirmable<>(null, content, () -> {
      Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
      write(row, TaskState.ALLOWED, chosen, row.reportedAt(), now);
      events.recordAgentRunStep(Action.AGENT_TASK_ALLOW, 200, owner, null);
      return now;
    });
  }

  /**
   * Takes back what the owner allowed. The task stays as a new one for as long as the helper's file has it. False when
   * the owner has no such task.
   */
  public boolean disallow(UUID owner, UUID id) {
    return Boolean.TRUE.equals(transaction.execute(status -> {
      if (!store.lockOwner(owner))
        return false;
      Task row = store.task(owner, id).orElse(null);
      if (row == null)
        return false;
      TaskDetails known = open(row).orElse(null);
      if (known == null)
        return store.delete(row);
      if (row.state() != TaskState.NEW)
        write(row, TaskState.NEW, new TaskDetails(known.entry(), Map.of()), row.reportedAt(), null);
      return true;
    }));
  }

  // ---- shared --------------------------------------------------------------------------------------------------------

  private void write(Task row, TaskState state, TaskDetails details, Instant reportedAt, Instant allowedAt) {
    long next = row.version() + 1;
    byte[] sealed = seals.seal(HelperSeals.Kind.TASK, row.owner(), row.id(), next, Task.bound(row.helper(), state),
      details.toBytes());
    if (!store.update(new Task(row.id(), row.owner(), row.helper(), state, sealed, next, reportedAt, allowedAt),
      row.version()))
      throw new IllegalStateException("agent task changed under its owner's lock");
  }

  private Optional<TaskDetails> open(Task row) {
    try {
      return seals.open(HelperSeals.Kind.TASK, row.owner(), row.id(), row.version(), row.bound(), row.sealed())
        .map(TaskDetails::fromBytes);
    } catch (IllegalArgumentException notReadable) {
      // Details that this release wouldn't write.
      return Optional.empty();
    }
  }

  private TaskDetails openNow(Task row) {
    try {
      return open(row).orElse(null);
    } catch (HelperSeals.Unavailable unopened) {
      return null;
    }
  }
}
