package dev.keynest.cli;

import java.io.Console;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.PrintStream;
import java.time.Duration;
import java.util.List;
import java.util.function.Consumer;

/** {@code keynest run}: starts a command with the secrets of a run token in its environment (ADR-0043 §7). */
public final class Main {
  private static final Duration PATIENCE = Duration.ofSeconds(60);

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
        case RUN -> {
        }
      }
      Console terminal = terminal();
      // Checked before the token is read or asked for.
      KeynestServer server = KeynestServer.from(host, PATIENCE);
      String token = new TokenSource(host, () -> terminal, messages).read(arguments.tokenFile());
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
