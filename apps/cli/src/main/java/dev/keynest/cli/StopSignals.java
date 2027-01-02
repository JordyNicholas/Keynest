package dev.keynest.cli;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Consumer;
import sun.misc.Signal;

/**
 * Keeps {@code keynest} running until its command ends, and passes stop signals on (ADR-0043 §7). Ctrl+C at a terminal
 * reaches the command by itself, so it isn't passed on there.
 */
final class StopSignals implements Runner.Watcher {
  private final boolean hasTerminal;
  private Process command;
  private boolean stop;

  StopSignals(boolean hasTerminal) {
    this.hasTerminal = hasTerminal;
  }

  /** Whether {@code keynest} has a controlling terminal, also when its output goes elsewhere. */
  static boolean controllingTerminal(Host host) {
    if (host.windows())
      return true;
    try (var ignored = Files.newInputStream(Path.of("/dev/tty"))) {
      return true;
    } catch (java.io.IOException | SecurityException none) {
      return false;
    }
  }

  @Override
  public void starting() {
    handle(this::received);
  }

  /** {@code received} gets the name of each signal that would end this program: TERM, HUP or INT. */
  static void handle(Consumer<String> received) {
    for (String name : List.of("TERM", "HUP", "INT"))
      try {
        Signal.handle(new Signal(name), signal -> received.accept(signal.getName()));
      } catch (IllegalArgumentException unknownHere) {
        // Windows has no SIGHUP.
      }
  }

  synchronized void received(String signal) {
    if (signal.equals("INT") && hasTerminal)
      return;
    stop = true;
    if (command != null)
      ask(command);
  }

  /** From now on signals go to this command, one that came just before it started included. */
  @Override
  public synchronized void started(Process process) {
    command = process;
    if (stop)
      ask(process);
  }

  /** Through the handle: {@link Process#destroy} would also close the command's output, and lose what it says last. */
  private static void ask(Process process) {
    process.toHandle().destroy();
  }
}
