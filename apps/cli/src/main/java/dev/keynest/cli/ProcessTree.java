package dev.keynest.cli;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.LongFunction;

/**
 * Everything one command started, so that it can be ended with the command (ADR-0047 §6). A program that its parent left
 * behind is found in two ways: it was seen while the parent lived, or it still has the run's ID in its environment, which
 * Windows doesn't show, and macOS not for its own programs. What neither finds lives on. What can't be ended is reported.
 */
final class ProcessTree implements Runner.Watcher {
  /** The variable that every program of a run inherits. */
  static final String VARIABLE = "KEYNEST_RUN";
  private static final Duration LOOK = Duration.ofMillis(200);
  /** How long a program has to end when it is asked to, before it is ended by force. */
  private static final Duration GENTLY = Duration.ofSeconds(5);
  private static final Duration BY_FORCE = Duration.ofSeconds(5);
  private static final Path PROCESSES = Path.of("/proc");
  private static final boolean MAC = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("mac");

  private final String mark;
  private final Duration limit;
  private final Runnable timeUp;
  private final Runnable stuck;
  private final boolean windows;
  /** The run's programs that were alive at the last look. */
  private final Set<ProcessHandle> seen = new HashSet<>();
  /** No program of the run is older than this. */
  private Instant began = Instant.EPOCH;
  private Process command;
  private boolean failed;
  private volatile boolean stop;
  private volatile boolean over;

  /**
   * @param timeUp told after the command's time was over while something of it still ran
   * @param stuck  told when the command itself, or something it started, couldn't be ended
   */
  ProcessTree(String run, Duration limit, boolean windows, Runnable timeUp, Runnable stuck) {
    this.mark = VARIABLE + "=" + run;
    this.limit = limit;
    this.windows = windows;
    this.timeUp = timeUp;
    this.stuck = stuck;
  }

  @Override
  public void starting() {
    // The signals are the helper's own. Windows may tell a program's start by a slightly slower clock.
    began = Instant.now().minusMillis(100);
  }

  @Override
  public void started(Process process) {
    synchronized (this) {
      command = process;
      seen.add(process.toHandle());
    }
    var looking = new Thread(this::watch, "command");
    looking.setDaemon(true);
    looking.start();
  }

  /** The command's own exit code, or {@code null} when it never started or still runs. */
  synchronized Integer exitCode() {
    return command == null || command.isAlive() ? null : command.exitValue();
  }

  /** Whether the command was started at all. */
  synchronized boolean wasStarted() {
    return command != null;
  }

  /** Ends the command now, or as soon as it starts. */
  void stop() {
    stop = true;
  }

  /** Until {@link #over()}, because the command can be gone while its output still waits to be shown. */
  private void watch() {
    long end = System.nanoTime() + limit.toNanos();
    while (!over) {
      look(false);
      boolean late = end - System.nanoTime() <= 0;
      if (late || stop) {
        boolean ran;
        boolean ended;
        synchronized (this) {
          if (over)
            return;
          ran = !living().isEmpty();
          ended = end();
        }
        // Only now, because a window that takes no output, such as one that is paused, holds up every message.
        if (!ended)
          stuck.run();
        if (late && ran)
          timeUp.run();
        return;
      }
      pause(LOOK);
    }
  }

  /** Ends what the command left behind, and the looking. False as with {@link #end}. */
  synchronized boolean over() {
    boolean ended = end();
    over = true;
    return ended;
  }

  /** Ends whatever still runs. False when something is left that couldn't be ended, or nobody can tell. */
  private synchronized boolean end() {
    // What couldn't be ended isn't tried again: the command's result waits for this.
    if (command == null || failed)
      return !failed;
    look(true);
    living().forEach(ProcessHandle::destroy);
    failed = !gone(GENTLY, false) && !gone(BY_FORCE, true);
    return !failed;
  }

  /** Looks twice, because a program can start another one while it is being ended. */
  private boolean gone(Duration patience, boolean force) {
    long end = System.nanoTime() + patience.toNanos();
    int nothing = 0;
    while (true) {
      boolean looked = look(true);
      List<ProcessHandle> living = living();
      nothing = looked && living.isEmpty() ? nothing + 1 : 0;
      boolean over = end - System.nanoTime() <= 0;
      if (nothing == 2 || nothing == 1 && over)
        return true;
      if (over)
        return false;
      if (force)
        living.forEach(ProcessHandle::destroyForcibly);
      pause(Duration.ofMillis(50));
    }
  }

  private synchronized List<ProcessHandle> living() {
    return seen.stream().filter(ProcessTree::lives).toList();
  }

  /** How many programs it still goes by. */
  synchronized int known() {
    return seen.size();
  }

  /**
   * Adds what the known programs started and drops those that ended.
   *
   * @param everywhere also by the mark
   * @return false when the system didn't say what runs
   */
  private synchronized boolean look(boolean everywhere) {
    try {
      Set<ProcessHandle> below = new HashSet<>();
      for (ProcessHandle one : List.copyOf(seen)) {
        if (below.contains(one))
          continue;
        // One that ends during this look is looked at once more.
        if (!one.isAlive())
          seen.remove(one);
        if (windows)
          addBelow(one, began, ProcessHandle::of, below);
        else
          one.descendants().forEach(below::add);
      }
      seen.addAll(below);
      if (everywhere)
        for (long marked : marked())
          ProcessHandle.of(marked).ifPresent(seen::add);
      return true;
    } catch (IOException | RuntimeException unknown) {
      return false;
    }
  }

  /**
   * Adds what a program started, on Windows. Only there the children of one that ended go on naming it as their parent,
   * and so do the children of every older program that had the same number. Those, and what they started, are none of the
   * run's.
   *
   * @param holder the program that has a number now
   */
  static void addBelow(ProcessHandle one, Instant began, LongFunction<Optional<ProcessHandle>> holder,
    Set<ProcessHandle> below) {
    List<ProcessHandle> found = one.descendants().toList();
    if (one.isAlive()) {
      below.addAll(found);
      return;
    }
    // Java can't tell the two kinds apart once the program is gone, so what it just found doesn't count.
    List<ProcessHandle> children = one.children().toList();
    if (holder.apply(one.pid()).filter(now -> !now.equals(one)).isPresent())
      return;
    for (ProcessHandle child : children)
      if (child.info().startInstant().filter(start -> !start.isBefore(began)).isPresent() && below.add(child))
        addBelow(child, began, holder, below);
  }

  private List<Long> marked() throws IOException {
    if (Files.isDirectory(PROCESSES.resolve("self")))
      return onLinux();
    return MAC ? onMac() : List.of();
  }

  private List<Long> onLinux() throws IOException {
    List<Long> marked = new ArrayList<>();
    try (DirectoryStream<Path> processes = Files.newDirectoryStream(PROCESSES, "[0-9]*")) {
      for (Path process : processes)
        try {
          String environment = new String(Files.readAllBytes(process.resolve("environ")), StandardCharsets.ISO_8859_1);
          if (("\0" + environment + "\0").contains("\0" + mark + "\0"))
            marked.add(Long.valueOf(process.getFileName().toString()));
        } catch (IOException | SecurityException notOurs) {
          // Another account's, or over by now.
        }
    }
    return marked;
  }

  private List<Long> onMac() throws IOException {
    var builder = new ProcessBuilder("/bin/ps", "-axEww", "-o", "pid=,command=").redirectErrorStream(true);
    Process list = builder.start();
    List<Long> marked = new ArrayList<>();
    try (var lines = list.inputReader(StandardCharsets.ISO_8859_1)) {
      for (String line; (line = lines.readLine()) != null;)
        if (line.contains(" " + mark)) {
          String pid = line.strip().split(" ", 2)[0];
          if (pid.matches("[0-9]{1,10}"))
            marked.add(Long.valueOf(pid));
        }
    }
    try {
      if (list.waitFor() != 0)
        throw new IOException("ps failed");
    } catch (InterruptedException stopped) {
      Thread.currentThread().interrupt();
    }
    return marked;
  }

  /** A program that ended and waits for its parent to notice runs nothing any more. Java calls it alive on Linux. */
  private static boolean lives(ProcessHandle process) {
    if (!process.isAlive())
      return false;
    Path state = PROCESSES.resolve(process.pid() + "/stat");
    try {
      if (!Files.exists(state))
        return true;
      String text = Files.readString(state, StandardCharsets.ISO_8859_1);
      // The name before it is in brackets and may hold anything.
      return !text.startsWith("Z", text.lastIndexOf(')') + 2);
    } catch (IOException | SecurityException over) {
      return process.isAlive();
    }
  }

  private static void pause(Duration time) {
    try {
      TimeUnit.NANOSECONDS.sleep(time.toNanos());
    } catch (InterruptedException ignored) {
      Thread.currentThread().interrupt();
    }
  }
}
