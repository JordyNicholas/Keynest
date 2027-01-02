package dev.keynest.cli;

import java.io.Console;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.function.Consumer;

/**
 * {@code keynest run}: starts a command with the secrets of a run token in its environment (ADR-0043 §7). And {@code
 * keynest helper}: starts commands that an agent asked for and the owner approved (ADR-0047 §6).
 */
public final class Main {
  private static final Duration PATIENCE = Duration.ofSeconds(60);
  private static final int MAX_CODE = 200;

  private Main() {
  }

  public static void main(String[] args) {
    // Java's strict quoting on Windows: an argument with a quote inside reaches a program unchanged.
    System.setProperty("jdk.lang.Process.allowAmbiguousCommands", "false");
    // JAVA_TOOL_OPTIONS can't turn the check of the server's name off.
    System.setProperty("jdk.internal.httpclient.disableHostnameVerification", "false");
    System.exit(run(Host.current(), args));
  }

  static int run(Host host, String... args) {
    PrintStream err = System.err;
    Consumer<String> messages = message -> err.println("keynest: " + message);
    try {
      Arguments arguments = Arguments.parse(args);
      switch (arguments.mode()) {
        case HELP -> {
          System.out.print(Arguments.USAGE);
          return 0;
        }
        case VERSION -> {
          System.out.println("keynest " + version());
          return 0;
        }
        case HELPER -> {
          return helper(host, arguments.file(), messages);
        }
        case RUN -> {
        }
      }
      Console terminal = terminal();
      // Checked before the token is read or asked for.
      KeynestServer server = KeynestServer.from(host, PATIENCE);
      String token = new TokenSource(host, () -> terminal, messages).read(arguments.file());
      List<Secret> secrets = server.secrets(token);
      boolean masking = arguments.masking() != null
        ? arguments.masking()
        : terminal == null || host.variable("CI") != null;
      // The bytes go through as they came, without the buffering and encoding of System.out.
      return new Runner(host, new FileOutputStream(FileDescriptor.out), new FileOutputStream(FileDescriptor.err),
        new StopSignals(StopSignals.controllingTerminal(host)), messages).run(arguments.command(), secrets, masking);
    } catch (RunFailure failure) {
      messages.accept(failure.getMessage());
      return failure.exitCode();
    } catch (RuntimeException | Error unexpected) {
      // Only its kind: a message could hold what was being worked on.
      messages.accept("something went wrong (" + unexpected.getClass().getSimpleName() + ")");
      return RunFailure.FAILED;
    }
  }

  /** {@code keynest helper}: until Ctrl+C, its session's end or something it can't go on with. */
  private static int helper(Host host, String file, Consumer<String> messages) throws RunFailure {
    Path tasks;
    try {
      tasks = Path.of(file).toAbsolutePath().normalize();
    } catch (InvalidPathException impossible) {
      throw new RunFailure("the task file's name can't be one");
    }
    var server = new HelperServer(Http.from(host, PATIENCE));
    var helper = new Helper(host, tasks, Helper.ownFiles(), () -> FileRights.of(host), server, Helper.EVERY,
      new FileOutputStream(FileDescriptor.out), new FileOutputStream(FileDescriptor.err), messages);
    messages.accept("tasks from " + tasks);
    return helper.run(() -> {
      String code = startCode(terminal());
      // Before that, Ctrl+C simply ends the program: there is nothing to close yet.
      StopSignals.handle(signal -> helper.stop());
      return code;
    });
  }

  /** Hidden at a terminal. Without one it is the first line of the input, and never an argument. */
  private static String startCode(Console terminal) {
    if (terminal != null) {
      char[] typed = terminal.readPassword("Start code: ");
      return typed == null ? null : new String(typed);
    }
    try {
      var line = new StringBuilder();
      for (int c; line.length() < MAX_CODE && (c = System.in.read()) >= 0 && c != '\n';)
        line.append((char) c);
      return line.toString();
    } catch (IOException none) {
      return null;
    }
  }

  /** From the module in a release file, or from the plain JAR's manifest. */
  private static String version() {
    var module = Main.class.getModule().getDescriptor();
    if (module != null)
      return module.rawVersion().orElse("(development build)");
    String version = Main.class.getPackage().getImplementationVersion();
    return version == null ? "(development build)" : version;
  }

  /** The terminal when both input and output are one. Java 22 and later give a console without one too, and say so. */
  private static Console terminal() {
    Console console = System.console();
    if (console == null)
      return null;
    try {
      return Boolean.FALSE.equals(Console.class.getMethod("isTerminal").invoke(console)) ? null : console;
    } catch (ReflectiveOperationException java21) {
      return console;
    }
  }
}
