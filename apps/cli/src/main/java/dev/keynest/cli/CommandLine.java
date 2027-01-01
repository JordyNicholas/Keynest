package dev.keynest.cli;

import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/** Finds the command and turns it into what {@link ProcessBuilder} starts without changing an argument (ADR-0043 §7). */
final class CommandLine {
  private CommandLine() {
  }

  static List<String> of(List<String> command, Host host) throws RunFailure {
    for (int i = 0; i < command.size(); i++) {
      String part = command.get(i);
      // U+FFFD is what Java makes of an argument it couldn't read in the system's encoding.
      if (!host.canPass(part) || part.indexOf('\uFFFD') >= 0)
        throw new RunFailure(RunFailure.FAILED, (i == 0 ? "the command's name" : "argument " + i)
          + " has a character this system's language setting can't pass on. On Linux, set LC_ALL=C.UTF-8");
    }
    return host.windows() ? windows(command, host) : command;
  }

  /** Why the system couldn't start the command, as {@code docker run} tells the two apart. */
  static RunFailure notStarted(List<String> command, Host host) {
    String name = command.get(0);
    if (!host.windows())
      try {
        if (name.contains("/")) {
          if (!Files.exists(Path.of(name)))
            return notFound();
        } else if (folders(host, ":").stream().noneMatch(folder -> Files.isRegularFile(folder.resolve(name))))
          return notFound();
      } catch (InvalidPathException impossible) {
        return notFound();
      }
    return new RunFailure(RunFailure.CANNOT_START, "the command can't be started. Check that it may be run");
  }

  private static RunFailure notFound() {
    return new RunFailure(RunFailure.NOT_FOUND, "the command wasn't found");
  }

  private static List<Path> folders(Host host, String separator) {
    List<Path> folders = new ArrayList<>();
    String path = host.variable("PATH");
    if (path != null)
      for (String folder : path.split(separator))
        try {
          String plain = folder.replace("\"", "");
          if (!plain.isBlank())
            folders.add(Path.of(plain));
        } catch (InvalidPathException ignored) {
          // Not a folder, so nothing is in it.
        }
    return folders;
  }

  // ---- Windows -------------------------------------------------------------------------------------------------------

  private static List<String> windows(List<String> command, Host host) throws RunFailure {
    Path program = findOnWindows(command.get(0), host);
    String name = program.toString();
    boolean batch = hasExtension(name, ".cmd") || hasExtension(name, ".bat");
    List<String> line = new ArrayList<>();
    if (batch && name.indexOf('%') >= 0)
      throw new RunFailure(RunFailure.CANNOT_START, "a .cmd or .bat file with % in its path can't be started safely");
    line.add(name);
    for (int i = 1; i < command.size(); i++)
      line.add(batch ? forBatch(command.get(i), i) : forProgram(command.get(i), i));
    return line;
  }

  /**
   * An argument for a {@code .cmd} or {@code .bat} file, which Windows runs through {@code cmd.exe}. Inside quotes only
   * these characters keep a meaning there, so they are refused instead of guessed at.
   */
  static String forBatch(String argument, int number) throws RunFailure {
    if (argument.indexOf('"') >= 0 || argument.indexOf('%') >= 0 || argument.indexOf('\n') >= 0
      || argument.indexOf('\r') >= 0)
      throw new RunFailure(RunFailure.CANNOT_START, "argument " + number
        + " has a quote, a % or a line break, which can't be passed safely to a .cmd or .bat file");
    return quoted(argument);
  }

  /**
   * An argument for a program. Java quotes it as Windows programs expect, but takes one that has quotes around it already
   * as quoted, and drops an empty one.
   */
  static String forProgram(String argument, int number) throws RunFailure {
    if (argument.isEmpty())
      return "\"\"";
    if (argument.length() > 1 && argument.startsWith("\"") && argument.endsWith("\""))
      throw new RunFailure(RunFailure.CANNOT_START,
        "argument " + number + " starts and ends with a quote, which can't be passed on unchanged on Windows");
    return argument;
  }

  /** In quotes, with backslashes at the end doubled, so the last one doesn't cancel the closing quote. */
  private static String quoted(String argument) {
    int end = argument.length();
    while (end > 0 && argument.charAt(end - 1) == '\\')
      end--;
    return "\"" + argument + argument.substring(end) + "\"";
  }

  /** Looks through {@code PATH} with the extensions in {@code PATHEXT}. The current folder isn't searched. */
  private static Path findOnWindows(String name, Host host) throws RunFailure {
    try {
      boolean hasFolder = name.indexOf('\\') >= 0 || name.indexOf('/') >= 0 || name.indexOf(':') >= 0;
      List<Path> places = hasFolder ? List.of(Path.of("")) : folders(host, ";");
      List<String> extensions = extensions(host);
      boolean complete = extensions.stream().anyMatch(extension -> hasExtension(name, extension));
      for (Path place : places)
        for (String extension : complete ? List.of("") : extensions) {
          Path candidate = place.resolve(name + extension);
          // Not isRegularFile, which misses the links that Microsoft Store programs such as Python have.
          if (Files.exists(candidate, LinkOption.NOFOLLOW_LINKS) && !Files.isDirectory(candidate))
            return candidate.toAbsolutePath();
        }
    } catch (InvalidPathException impossible) {
      // No file can have this name.
    }
    throw notFound();
  }

  /** The extensions Windows can start directly, in the order of {@code PATHEXT}. */
  private static List<String> extensions(Host host) {
    List<String> startable = List.of(".com", ".exe", ".bat", ".cmd");
    String set = host.variable("PATHEXT");
    if (set == null)
      return startable;
    return Arrays.stream(set.toLowerCase(Locale.ROOT).split(";")).map(String::strip).filter(startable::contains)
      .distinct().toList();
  }

  private static boolean hasExtension(String name, String extension) {
    return name.toLowerCase(Locale.ROOT).endsWith(extension);
  }
}
