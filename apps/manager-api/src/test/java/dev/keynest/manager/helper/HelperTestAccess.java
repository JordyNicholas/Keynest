package dev.keynest.manager.helper;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.context.ApplicationContext;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Lets tests take a step without a passkey, and run what a start and the clean-up job do when they choose. */
public final class HelperTestAccess {
  private HelperTestAccess() {
  }

  /** What a start of the application does before it accepts requests. */
  public static void start(ApplicationContext context) {
    context.getBean(HelperMaintenance.class).afterPropertiesSet();
  }

  /** The clean-up, without its lease. */
  public static void clean(ApplicationContext context) {
    context.getBean(HelperEndings.class).removeOver(java.time.Duration.ofDays(90));
  }

  /** A started helper's session, under the key the server writes with now. */
  public static String started(ApplicationContext context, UUID owner, String name) {
    var helpers = context.getBean(Helpers.class);
    String code = confirmed(context, owner, () -> helpers.start(owner, null, name)).code();
    return helpers.exchange(code).orElseThrow().session();
  }

  /** Reports one task and allows it with this login. */
  public static void allowed(ApplicationContext context, UUID owner, String session, String task, UUID login) {
    byte[] digest = Helpers.digestOf(session).orElseThrow();
    var tasks = context.getBean(HelperTasks.class);
    var entry = new TaskEntry(task, "/bin/true", List.of(), "/", List.of("A"), List.of(), 1);
    context.getBean(Helpers.class).during(digest, caller -> tasks.report(caller, List.of(entry))).orElseThrow();
    var shown = tasks.list(owner).getFirst();
    confirmed(context, owner, () -> tasks.allow(owner, shown.id(), shown.version(), Map.of("A", login)));
  }

  /** A connected agent that may ask asks for this task, whose login is called {@code title}. */
  public static UUID asked(ApplicationContext context, UUID owner, String task, String title) {
    UUID agent = UUID.randomUUID();
    var at = java.time.OffsetDateTime.now(java.time.ZoneOffset.UTC);
    byte[] digest = new byte[32];
    java.util.concurrent.ThreadLocalRandom.current().nextBytes(digest);
    context.getBean(org.springframework.jdbc.core.JdbcTemplate.class).update(
      "INSERT INTO agent_connections (id, owner_id, client_id, name, scope, resource, return_address, approved_at, "
        + "expires_at, code_expires_at, exchanged_at, token_digest) VALUES (?,?,'c','n','s','r','a',?,?,?,?,?)",
      agent, owner, at, at.plusDays(7), at, at, digest);
    confirmed(context, owner,
      () -> context.getBean(AskPermissions.class).allow(owner, agent, "n", at.plusDays(7).toInstant(), 1));
    var runs = context.getBean(Runs.class);
    return runs.forOwner(owner,
      () -> runs.ask(new Runs.Agent(owner, agent, "n", at.toInstant()), task, "https://keynest.example", ids -> {
        Map<UUID, RunPlan.Login> logins = new java.util.HashMap<>();
        ids.forEach(id -> logins.put(id, new RunPlan.Login(id, title, 1, at.toInstant())));
        return logins;
      })).orElseThrow().run().id();
  }

  /** The owner's helper reports the files, the owner approves, and the helper picks the run up. */
  public static void handedOver(ApplicationContext context, UUID owner, String session, UUID run) {
    byte[] digest = Helpers.digestOf(session).orElseThrow();
    var runs = context.getBean(Runs.class);
    var helpers = context.getBean(Helpers.class);
    var entry = context.getBean(HelperTasks.class).list(owner).getFirst().entry();
    var found = new FoundFiles(entry, "a".repeat(64), Map.of());
    helpers.during(digest, caller -> runs.checked(caller, run, found)).orElseThrow();
    confirmed(context, owner, () -> runs.approve(owner, run, 2));
    var release = helpers
      .during(digest, caller -> runs.release(caller, run, found, plan -> Optional.of(Map.of("A", "x")))).orElseThrow();
    if (release.step() != Runs.Step.DONE)
      throw new IllegalStateException(release.step().name());
  }

  public static void declined(ApplicationContext context, UUID owner, UUID run) {
    var runs = context.getBean(Runs.class);
    runs.forOwner(owner, () -> runs.decline(owner, run)).orElseThrow();
  }

  /** The states of the owner's ended runs with the name of each login; {@code ?} for one that can't be opened. */
  public static List<String> receipts(ApplicationContext context, UUID owner) {
    var runs = context.getBean(Runs.class);
    return runs.forOwner(owner, () -> runs.ended(owner)).orElseThrow().stream()
      .map(run -> run.state() + " " + (run.plan() == null ? "?" : run.plan().logins().get("A").title())).toList();
  }

  /** As a password change ends everything of the owner. */
  public static void endAll(ApplicationContext context, UUID owner) {
    confirmed(context, owner, () -> new Confirmable<>(null, "", () -> {
      context.getBean(HelperEndings.class).endAll(owner);
      return owner;
    }));
  }

  /** What a request with this session would find: its task's state, or empty when the session is refused. */
  public static Optional<Map<String, String>> used(ApplicationContext context, String session) {
    byte[] digest = Helpers.digestOf(session).orElseThrow();
    var tasks = context.getBean(HelperTasks.class);
    return context.getBean(Helpers.class).during(digest, caller -> {
      Map<String, String> states = new java.util.TreeMap<>();
      tasks.list(caller.owner())
        .forEach(task -> states.put(task.entry() == null ? "?" : task.entry().name(), task.state()));
      return states;
    });
  }

  private static <T> T confirmed(ApplicationContext context, UUID owner, Supplier<Confirmable<T>> step) {
    return new TransactionTemplate(context.getBean(PlatformTransactionManager.class)).execute(status -> {
      if (!context.getBean(HelperStore.class).lockOwner(owner))
        throw new IllegalStateException("no such owner");
      var ready = step.get();
      if (ready.refusal() != null)
        throw new IllegalStateException(ready.refusal().name());
      return ready.step().get();
    });
  }
}
