package dev.keynest.cli;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * What was asked for on the command line: {@code keynest run [options] -- command [arguments]} or {@code keynest helper}.
 * {@code file} holds the run token, or the tasks.
 */
record Arguments(Mode mode, String file, Boolean masking, List<String> command) {
  enum Mode {
    RUN, HELPER, HELP, VERSION
  }

  static final String USAGE = """
    Usage: keynest run [options] -- command [arguments]
           keynest helper [--tasks FILE]

    keynest run starts the command with the secrets of a run token in its environment.

    Options:
      --token-file FILE  Read the run token from this file
      --masking          Always hide the secrets in the command's output
      --no-masking       Never hide them; the command gets the output directly
      --help             Show this help
      --version          Show the version

    Environment:
      KEYNEST_URL         The address of your Keynest, such as https://keynest.example.com
      KEYNEST_TOKEN       The run token
      KEYNEST_TOKEN_FILE  Or a file that holds it
      KEYNEST_CA_FILE     A PEM file with your own certificate authority, trusted besides the usual ones

    Without a token, keynest asks for one at a terminal. Unless you choose, secrets of 8 characters or
    more are hidden when the output is captured, as in CI, and not at a terminal.

    keynest helper waits for runs that an AI agent asks for and you approve, and starts only the
    commands in your own task file. It is being built: use it with made-up logins only.

    Options:
      --tasks FILE       Your task file; keynest-tasks.json in this folder if you leave it out

    Exit codes of keynest run: the command's own; 125 when Keynest fails, 126 when the command can't be started,
    127 when it isn't found.
    """;

  static Arguments parse(String... args) throws RunFailure {
    List<String> left = new ArrayList<>(Arrays.asList(args));
    if (left.isEmpty())
      return new Arguments(Mode.HELP, null, null, List.of());
    switch (left.remove(0)) {
      case "run" -> {
      }
      case "helper" -> {
        return helper(left);
      }
      case "--help", "-h", "help" -> {
        return new Arguments(Mode.HELP, null, null, List.of());
      }
      case "--version", "version" -> {
        return new Arguments(Mode.VERSION, null, null, List.of());
      }
      default -> throw new RunFailure("unknown command. Try: keynest run -- command");
    }
    String tokenFile = null;
    Boolean masking = null;
    while (!left.isEmpty() && left.get(0).startsWith("-")) {
      String option = left.remove(0);
      if (option.equals("--"))
        break;
      switch (option) {
        case "--help", "-h" -> {
          return new Arguments(Mode.HELP, null, null, List.of());
        }
        case "--masking" -> masking = true;
        case "--no-masking" -> masking = false;
        case "--token-file" -> {
          if (left.isEmpty() || left.get(0).isEmpty())
            throw new RunFailure("--token-file needs a file name");
          tokenFile = left.remove(0);
        }
        default -> {
          if (!option.startsWith("--token-file=") || option.endsWith("="))
            // Not repeated: someone may have tried to pass a token this way.
            throw new RunFailure(
              "unknown option before the command. Put -- before the command, and see keynest --help");
          tokenFile = option.substring("--token-file=".length());
        }
      }
    }
    if (left.isEmpty())
      throw new RunFailure("no command to start. Try: keynest run -- command");
    return new Arguments(Mode.RUN, tokenFile, masking, List.copyOf(left));
  }

  private static Arguments helper(List<String> left) throws RunFailure {
    String file = TaskFile.NAME;
    while (!left.isEmpty()) {
      String option = left.remove(0);
      if (option.equals("--help") || option.equals("-h"))
        return new Arguments(Mode.HELP, null, null, List.of());
      if (option.equals("--tasks") && !left.isEmpty() && !left.get(0).isEmpty())
        file = left.remove(0);
      else if (option.startsWith("--tasks=") && !option.endsWith("="))
        file = option.substring("--tasks=".length());
      else
        // Not repeated: someone may have tried to pass the start code this way.
        throw new RunFailure("keynest helper takes only --tasks FILE. It asks for the start code by itself");
    }
    return new Arguments(Mode.HELPER, file, null, List.of());
  }
}
