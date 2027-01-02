package dev.keynest.cli;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * {@code keynest helper} (ADR-0047 §6): runs commands from the owner's own file when they approved them, and nothing
 * else. It writes nothing to the disk, opens no port, and never starts a command unless Keynest just handed over the
 * logins for it. One command runs at a time.
 */
final class Helper {
  static final Duration EVERY = Duration.ofSeconds(5);
  /** How long after a command's end Keynest still takes the news. */
  private static final Duration TELLING = Duration.ofSeconds(110);
  /** How long stopping takes at most: ending the command, and telling how it ended. */
  private static final Duration LAST_WORDS = Duration.ofSeconds(18);
  /** What cmd.exe acts on when a script puts it on a command line. */
  private static final String ACTIVE_IN_CMD = "&|<>^%!\"()";
  /** More than any Java has. */
  private static final int MAX_OWN_FILES = 20_000;
  private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("HH:mm");

  private final Host host;
  private final Path file;
  private final List<Path> own;
  private final RightsCheck.Look rights;
  private final HelperServer server;
  private final Duration every;
  private final OutputStream out;
  private final OutputStream err;
  private final Consumer<String> messages;

  /** Runs that a command was started for. A server that names one again gets nothing started. */
  private final Set<String> used = new HashSet<>();
  /** Runs that couldn't be answered, so that each is explained once. */
  private final Set<String> given = new HashSet<>();
  private List<TaskFile.Task> tasks;
  /** What the server knows; {@code null} while it has to be told. */
  private List<TaskFile.Task> reported;
  private String trouble;
  private ProcessTree running;
  private Thread runner;
  private boolean stop;
  private boolean leftovers;

  /** @param own the files of the {@code keynest} program itself */
  Helper(Host host, Path file, List<Path> own, RightsCheck.Look rights, HelperServer server, Duration every,
    OutputStream out, OutputStream err, Consumer<String> messages) {
    this.host = host;
    this.file = file;
    this.own = own;
    this.rights = rights;
    this.server = server;
    this.every = every;
    this.out = out;
    this.err = err;
    this.messages = messages;
  }

  /** Works until it is told to stop, and returns the exit code. */
  int run(Supplier<String> code) throws RunFailure {
    tasks = TaskFile.read(file, host.windows());
    checkOwn();
    for (TaskFile.Task task : tasks)
      checkRights(task);
    for (TaskFile.Task task : tasks)
      try {
        look(task);
      } catch (RunFailure missing) {
        say(missing.getMessage());
      }
    HelperServer.Session session = server.start(code.get());
    say("connected as " + shown(session.name()) + until(session.expiresAt()) + ". Agents can ask for a run while this "
      + "window is open. Ctrl+C ends it");
    int exit = 0;
    boolean orderly = false;
    try {
      while (!stopped()) {
        turn();
        pause();
      }
      orderly = true;
    } catch (HelperServer.Over over) {
      orderly = true;
      say("Keynest ended this helper's session, so it stops. To go on, start it again with a new start code"
        + (busy() ? ". The command that runs goes on until it ends, or until you press Ctrl+C" : ""));
      exit = RunFailure.FAILED;
    } finally {
      // Nothing may go on with a login when this program breaks.
      if (!orderly)
        stop();
      finish();
      if (left())
        say("a program that the command started is still running and couldn't be ended. Look for it yourself");
    }
    return left() ? RunFailure.FAILED : exit;
  }

  /** From another thread, such as Ctrl+C: ends the command that runs, and then the helper. */
  synchronized void stop() {
    stop = true;
    server.hurry();
    if (running != null)
      running.stop();
    notifyAll();
  }

  private synchronized boolean stopped() {
    return stop || leftovers;
  }

  private synchronized void pause() {
    long end = System.nanoTime() + every.toNanos();
    try {
      for (long left; !stopped() && (left = end - System.nanoTime()) > 0;)
        wait(Math.max(1, left / 1_000_000));
    } catch (InterruptedException ignored) {
      stop = true;
    }
  }

  // ---- one look ------------------------------------------------------------------------------------------------------

  private void turn() throws HelperServer.Over {
    try {
      reload();
      HelperServer.Work work = server.work();
      for (Map.Entry<String, String> one : work.check().entrySet())
        if (!stopped())
          check(one.getKey(), one.getValue());
      for (Map.Entry<String, String> one : work.ready().entrySet())
        if (!busy() && !stopped())
          start(one.getKey(), one.getValue());
      calm();
    } catch (Http.Unanswered unanswered) {
      trouble(unanswered.getMessage() + ". Trying again");
    } catch (HelperServer.Refused refused) {
      trouble(refused.getMessage() + ". Trying again");
    }
  }

  /** Said once until it is over, because a server can be away for hours. */
  private void trouble(String what) {
    if (!what.equals(trouble))
      say(what);
    trouble = what;
  }

  private void calm() {
    if (trouble != null)
      say("Keynest answers again");
    trouble = null;
  }

  /** Reads the task file again, because its owner may have changed it, and reports what is new. */
  private void reload() throws Http.Unanswered, HelperServer.Over, HelperServer.Refused {
    List<TaskFile.Task> now;
    try {
      now = TaskFile.read(file, host.windows());
    } catch (RunFailure broken) {
      if (tasks != null)
        say(broken.getMessage() + ". No task runs until it is right again");
      tasks = null;
      return;
    }
    tasks = now;
    if (now.equals(reported))
      return;
    Map<String, String> states;
    try {
      states = server.report(now);
    } catch (HelperServer.Refused refused) {
      if (!refused.answer.error().equals("HELPER_TASKS_REFUSED"))
        throw refused;
      // What Keynest knew before stays as it is, and so do the runs of it that still fit.
      reported = now;
      say("Keynest doesn't accept this task file, so what is new in it can't be allowed. Is this keynest up to date?");
      return;
    }
    reported = now;
    if (now.isEmpty())
      say("the task file has no tasks");
    for (TaskFile.Task task : now)
      say("task " + task.name() + ": " + switch (states.getOrDefault(task.name(), "")) {
        case "ALLOWED" -> "allowed";
        case "CHANGED" -> "changed, so it waits for you under Agent tasks in Keynest's account settings";
        case "NEW" -> "new, and waits for you under Agent tasks in Keynest's account settings";
        default -> "Keynest didn't say what it thinks of it";
      });
  }

  private TaskFile.Task task(String name) {
    return tasks == null ? null : tasks.stream().filter(one -> one.name().equals(name)).findFirst().orElse(null);
  }

  /** An agent asked: what the files hold now goes to the page where the owner decides. */
  private void check(String run, String name) throws Http.Unanswered, HelperServer.Over {
    TaskFile.Task task = task(name);
    if (task == null || given.contains(run))
      return;
    try {
      checkRights(task);
      server.files(run, task, look(task));
      say("an agent asks to run " + name + ". You decide under Agent requests in Keynest");
    } catch (RunFailure problem) {
      given.add(run);
      say("an agent asked to run " + name + ", and it can't. " + sentence(problem.getMessage()));
    } catch (HelperServer.Refused over) {
      // Withdrawn meanwhile, or the server's trouble. If it still waits, the next look says so.
    }
  }

  // ---- an approved run -----------------------------------------------------------------------------------------------

  private synchronized boolean busy() {
    return running != null;
  }

  private void start(String run, String name) throws HelperServer.Refused, HelperServer.Over {
    if (used.contains(run)) {
      if (given.add(run))
        say("Keynest named a run again that was already started. Nothing was started");
      return;
    }
    TaskFile.Task task = task(name);
    if (task == null || given.contains(run))
      return;
    Fingerprints found;
    try {
      checkOwn();
      checkRights(task);
      found = look(task);
    } catch (RunFailure problem) {
      given.add(run);
      say(name + " was approved and isn't started. " + sentence(problem.getMessage()));
      return;
    }
    List<Secret> secrets;
    try {
      secrets = server.pickUp(run, task, found);
    } catch (Http.Unanswered unanswered) {
      given.add(run);
      notStarted(run, name, "Keynest's answer got lost");
      return;
    } catch (HelperServer.Refused refused) {
      String why = refused.answer.error();
      if (refused.answer.status() == 503 && why.equals("HELPER_FAILED"))
        // Keynest handed over nothing, and the approval still lasts for a while.
        throw refused;
      // Nothing else is tried again by itself: the login may have been on its way.
      given.add(run);
      if (refused.answer.status() == 409)
        say(name + " isn't started, because "
          + (why.equals("HELPER_RUN_WITHDRAWN")
            ? "something changed since you approved it. The agent has to ask again"
            : "it can't be picked up any more"));
      else
        notStarted(run, name, refused.getMessage());
      return;
    }
    used.add(run);
    try {
      // The last look. What changes after it can't be noticed (ADR-0047, "What stays impossible to prevent").
      if (!found.equals(Fingerprints.of(task)))
        throw new RunFailure("a file changed just now");
      checkSecrets(task, secrets);
    } catch (RunFailure problem) {
      notStarted(run, name, problem.getMessage());
      return;
    }
    if (!begin(run, task, secrets))
      notStarted(run, name, "the helper was stopped");
  }

  /** A batch file that puts such a secret on a command line would run part of it. */
  private void checkSecrets(TaskFile.Task task, List<Secret> secrets) throws RunFailure {
    if (!host.windows() || !task.program().matches("(?i).*\\.(cmd|bat)"))
      return;
    for (Secret secret : secrets)
      if (secret.value().chars().anyMatch(c -> c < 0x20 || ACTIVE_IN_CMD.indexOf(c) >= 0))
        throw new RunFailure("the login for " + secret.name() + " has a character that a .cmd or .bat file can't be "
          + "given safely. Let the task start another kind of program, or give the login a password without "
          + String.join(" ", ACTIVE_IN_CMD.split("")));
  }

  private void notStarted(String run, String name, String why) {
    say(name + " isn't started. " + sentence(why));
    try {
      server.ended(run, null);
    } catch (Http.Unanswered | HelperServer.Refused | HelperServer.Over untold) {
      // Keynest shows such a run as unknown.
    }
  }

  /** False when the helper was told to stop meanwhile. */
  private boolean begin(String run, TaskFile.Task task, List<Secret> secrets) {
    var tree = new ProcessTree(run, Duration.ofMinutes(task.minutes()), host.windows(),
      () -> say(task.name() + " took longer than its " + task.minutes() + " minutes and had to end"), this::leftover);
    synchronized (this) {
      if (stop)
        return false;
      running = tree;
      runner = new Thread(() -> execute(run, task, secrets, tree), "run");
      runner.start();
      return true;
    }
  }

  private synchronized void leftover() {
    leftovers = true;
    server.hurry();
    notifyAll();
  }

  private void execute(String run, TaskFile.Task task, List<Secret> secrets, ProcessTree tree) {
    say(task.name() + " starts");
    String problem = null;
    try {
      new Runner(host, out, err, tree, this::say).run(task.command(), secrets, true,
        new Runner.Place(Path.of(task.folder()), false, Map.of(ProcessTree.VARIABLE, run)));
    } catch (RunFailure notStarted) {
      problem = notStarted.getMessage();
    } catch (RuntimeException | Error unexpected) {
      problem = "something went wrong (" + unexpected.getClass().getSimpleName() + ")";
    }
    boolean clean = tree.over();
    Integer exit = tree.exitCode();
    boolean lost = exit == null && tree.wasStarted();
    if (!clean || lost)
      leftover();
    if (lost)
      // It can't be ended, which run() says. Keynest will show the result as unknown.
      return;
    say(task.name() + (exit == null
      ? " isn't started. " + sentence(Objects.requireNonNullElse(problem, "It didn't say why"))
      : " ended with exit code " + exit));
    tell(run, exit);
    synchronized (this) {
      running = null;
      notifyAll();
    }
  }

  /** Until Keynest knows, or stops waiting for it. */
  private void tell(String run, Integer exit) {
    long end = System.nanoTime() + TELLING.toNanos();
    while (true)
      try {
        server.ended(run, exit);
        return;
      } catch (HelperServer.Over over) {
        say("Keynest wasn't told how it ended, because this helper's session is over. It shows the result as unknown");
        return;
      } catch (Http.Unanswered | HelperServer.Refused untold) {
        if (untold instanceof HelperServer.Refused refused && refused.answer.status() == 409
          || end - System.nanoTime() <= 0 || stopped()) {
          say("Keynest couldn't be told how it ended and shows the result as unknown");
          return;
        }
        pause();
      }
  }

  private synchronized boolean left() {
    return leftovers;
  }

  /** Waits for the command, which {@link #stop} or its own time ends, and closes the session. */
  private void finish() {
    Thread last;
    synchronized (this) {
      last = runner;
    }
    try {
      // Its result still has to be told. A command that can't be ended isn't waited for, and after Ctrl+C neither is a
      // window that takes no output.
      long asked = 0;
      while (last != null && last.isAlive() && (asked == 0 || System.nanoTime() - asked < LAST_WORDS.toNanos())) {
        if (asked == 0 && stopped())
          asked = System.nanoTime();
        last.join(100);
      }
      server.close();
    } catch (InterruptedException | Http.Unanswered | HelperServer.Refused | HelperServer.Over over) {
      // It ends by itself when nothing is heard from this helper.
    }
  }

  // ---- what only the owner may change --------------------------------------------------------------------------------

  private void checkOwn() throws RunFailure {
    RightsCheck check = rights.now();
    for (Path one : own)
      check.check(one, "the keynest program", false);
    check.check(file, "the task file", false);
  }

  /** What the task's files hold, if its command could be started as it is. Found out before any login is asked for. */
  private Fingerprints look(TaskFile.Task task) throws RunFailure {
    Fingerprints found = Fingerprints.of(task);
    try {
      CommandLine.of(task.command(), host);
    } catch (RunFailure impossible) {
      throw new RunFailure("task " + task.name() + " can't run: " + impossible.getMessage());
    }
    if (!Files.isDirectory(Path.of(task.folder())))
      throw new RunFailure("task " + task.name() + " can't run: its folder isn't there");
    return found;
  }

  /**
   * For a file that isn't there, who could put one there: otherwise another account could take it away just for this
   * look. {@link Fingerprints} says that it is missing.
   */
  private void checkRights(TaskFile.Task task) throws RunFailure {
    RightsCheck check = rights.now();
    check(check, Path.of(task.program()), "the program of task " + task.name(), true);
    check(check, Path.of(task.folder()), "the folder of task " + task.name(), false);
    for (String watched : task.watch())
      check(check, task.watched(watched), watched + ", which task " + task.name() + " watches", false);
  }

  private static void check(RightsCheck rights, Path path, String what, boolean alone) throws RunFailure {
    Path there = path;
    while (!Files.exists(there) && there.getParent() != null)
      there = there.getParent();
    if (!Files.exists(there))
      // A drive that isn't there. Its task can't run, and the others can.
      return;
    rights.check(there, what, alone && there.equals(path));
  }

  // ---- messages ------------------------------------------------------------------------------------------------------

  private void say(String message) {
    messages.accept(LocalTime.now().format(CLOCK) + " " + message);
  }

  private static String sentence(String text) {
    return Character.toUpperCase(text.charAt(0)) + text.substring(1);
  }

  /** Text from the server, without anything that a terminal acts on. */
  private static String shown(String text) {
    return text.codePoints().limit(64)
      .filter(c -> !Character.isISOControl(c) && Character.getType(c) != Character.FORMAT)
      .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append).toString();
  }

  private static String until(String time) {
    try {
      return " until " + CLOCK.format(Instant.parse(time).atZone(ZoneId.systemDefault()));
    } catch (DateTimeException unknown) {
      return "";
    }
  }

  /** The files that {@code keynest} itself runs from: its Java and its own code. */
  static List<Path> ownFiles() throws RunFailure {
    try {
      Path home = Path.of(System.getProperty("java.home"));
      List<Path> own = new ArrayList<>();
      try (var files = Files.walk(home)) {
        files.limit(MAX_OWN_FILES).forEach(own::add);
      }
      if (own.size() == MAX_OWN_FILES)
        throw new IOException("more files than a Java has");
      // Some systems' Java has a link to a file that isn't installed, such as its source.
      own.removeIf(one -> !Files.exists(one));
      var source = Helper.class.getProtectionDomain().getCodeSource();
      // In a release file the code is in Java's own folder, and the launcher beside that.
      if (source != null && source.getLocation() != null && "file".equals(source.getLocation().getProtocol()))
        own.add(Path.of(source.getLocation().toURI()));
      else
        for (String launcher : List.of("keynest", "keynest.exe")) {
          Path beside = home.resolveSibling(launcher);
          if (Files.exists(beside))
            own.add(beside);
        }
      return own;
    } catch (IOException | RuntimeException | java.net.URISyntaxException unknown) {
      throw new RunFailure("can't find keynest's own files, so nothing can be checked");
    }
  }
}
