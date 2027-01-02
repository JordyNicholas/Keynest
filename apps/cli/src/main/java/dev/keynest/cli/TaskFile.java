package dev.keynest.cli;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The owner's task file (ADR-0047 §2): the only commands a helper ever starts. The server checks the same rules; here each
 * refusal says which entry and which part is wrong, because the server's answer can't.
 */
final class TaskFile {
  static final String NAME = "keynest-tasks.json";
  private static final int MAX_BYTES = 500 * 1024;
  private static final int MAX_TASKS = 20;
  private static final int MAX_SECRETS = 5;
  private static final int MAX_WATCHED = 50;
  private static final int MAX_MINUTES = 120;
  private static final int MAX_ARGUMENTS = 100;
  private static final int MAX_PATH = 1024;
  private static final int MAX_ARGUMENT = 4096;
  private static final int MAX_ARGUMENTS_TOTAL = 16 * 1024;
  private static final Set<String> FIELDS = Set.of("name", "program", "arguments", "folder", "secrets", "watch",
    "minutes");
  private static final Pattern TASK_NAME = Pattern.compile("[a-z0-9-]{1,40}");
  /** Characters that show as nothing or as a blank but are in a class of letters, marks or symbols. */
  private static final Pattern UNSEEN = Pattern.compile("[\\u034F\\u115F\\u1160\\u17B4\\u17B5\\u180B-\\u180F\\u2800"
    + "\\u3164\\uFE00-\\uFE0F\\uFFA0\\uFFFC\\x{13441}\\x{13442}\\x{16FE4}\\x{1D159}\\x{E0000}-\\x{E0FFF}]");
  private static final Pattern SHARE = Pattern.compile("[/\\\\]{2}.*");

  /** One command as its owner wrote it down. */
  record Task(String name, String program, List<String> arguments, String folder, List<String> secrets,
    List<String> watch, int minutes) {
    /** As it is reported. */
    Map<String, Object> toJson() {
      Map<String, Object> json = new LinkedHashMap<>();
      json.put("name", name);
      json.put("program", program);
      json.put("arguments", arguments);
      json.put("folder", folder);
      json.put("secrets", secrets);
      json.put("watch", watch);
      json.put("minutes", minutes);
      return json;
    }

    List<String> command() {
      List<String> command = new ArrayList<>(List.of(program));
      command.addAll(arguments);
      return command;
    }

    /** A watched file may be written as beside the command's folder. */
    Path watched(String file) {
      return Path.of(folder).resolve(file);
    }
  }

  private TaskFile() {
  }

  static List<Task> read(Path file, boolean windows) throws RunFailure {
    String text;
    try (InputStream in = Files.newInputStream(file)) {
      byte[] bytes = in.readNBytes(MAX_BYTES + 1);
      if (bytes.length > MAX_BYTES)
        throw new RunFailure("the task file is too large. It may have " + MAX_BYTES / 1024 + " KB");
      text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
    } catch (CharacterCodingException notText) {
      throw new RunFailure("the task file isn't UTF-8 text");
    } catch (IOException | SecurityException unreadable) {
      throw new RunFailure("can't read the task file " + file);
    }
    try {
      // Windows editors may put this mark first.
      return parse(text.startsWith("\uFEFF") ? text.substring(1) : text, windows);
    } catch (Json.Malformed malformed) {
      throw new RunFailure("the task file isn't valid JSON. On Windows, write \\\\ for each \\ in a path");
    }
  }

  static List<Task> parse(String text, boolean windows) throws RunFailure, Json.Malformed {
    if (!(Json.read(text) instanceof Map<?, ?> root) || !root.keySet().equals(Set.of("tasks"))
      || !(root.get("tasks") instanceof List<?> list))
      throw new RunFailure("the task file must be {\"tasks\": [...]} and nothing else");
    if (list.size() > MAX_TASKS)
      throw new RunFailure("the task file has " + list.size() + " tasks, and " + MAX_TASKS + " are the most");
    List<Task> tasks = new ArrayList<>();
    Set<String> names = new HashSet<>();
    for (int i = 0; i < list.size(); i++) {
      Task task = new Reader(i + 1, windows).task(list.get(i));
      if (!names.add(task.name()))
        throw new RunFailure("two tasks are called " + task.name());
      tasks.add(task);
    }
    return tasks;
  }

  /** Reads one entry and says where in it something is wrong. */
  private static final class Reader {
    private final boolean windows;
    private String where;

    Reader(int number, boolean windows) {
      this.where = "task " + number;
      this.windows = windows;
    }

    Task task(Object entry) throws RunFailure {
      if (!(entry instanceof Map<?, ?> fields))
        throw wrong("isn't an object");
      for (Object field : fields.keySet())
        if (!FIELDS.contains(field))
          throw wrong("has a field that isn't known. The fields are name, program, arguments, folder, secrets, watch "
            + "and minutes");
      if (!(fields.get("name") instanceof String name) || !TASK_NAME.matcher(name).matches())
        throw wrong("needs a name of 1 to 40 characters from a-z, 0-9 and -");
      where = "task " + name;
      String program = path(fields.get("program"), "program");
      String folder = path(fields.get("folder"), "folder");
      if (windows && !program.matches("(?i).*\\.(exe|com|cmd|bat)"))
        throw wrong(
          "needs a program that ends with .exe, .com, .cmd or .bat. To run a script of another kind, name the "
            + "program that runs it");
      List<String> arguments = texts(fields.get("arguments"), "arguments", MAX_ARGUMENTS);
      int total = 0;
      for (int i = 0; i < arguments.size(); i++) {
        check(arguments.get(i), "argument " + (i + 1), MAX_ARGUMENT);
        total += arguments.get(i).length();
      }
      if (total > MAX_ARGUMENTS_TOTAL)
        throw wrong("has arguments of " + total + " characters together, and " + MAX_ARGUMENTS_TOTAL + " are the most");
      List<String> secrets = texts(fields.get("secrets"), "secrets", MAX_SECRETS);
      if (secrets.isEmpty())
        throw wrong("needs 1 to " + MAX_SECRETS + " variable names in secrets");
      for (String secret : secrets)
        if (!VariableNames.allowed(secret))
          throw wrong("has a name in secrets that can't be used. Use A-Z, 0-9 and _, such as DEPLOY_TOKEN, and none "
            + "that changes how programs start");
      List<String> watch = texts(fields.get("watch"), "watch", MAX_WATCHED);
      for (int i = 0; i < watch.size(); i++) {
        String file = watch.get(i);
        check(file, "watch entry " + (i + 1), MAX_PATH);
        if (file.isEmpty() || SHARE.matcher(file).matches())
          throw wrong("has a watch entry " + (i + 1) + " that is empty or on a network share");
        usable(folder, file, "watch entry " + (i + 1));
      }
      if (new HashSet<>(secrets).size() < secrets.size() || new HashSet<>(watch).size() < watch.size())
        throw wrong("has the same name twice in secrets or watch");
      if (!(fields.get("minutes") instanceof Double minutes) || minutes != Math.rint(minutes) || minutes < 1
        || minutes > MAX_MINUTES)
        throw wrong("needs minutes, a whole number from 1 to " + MAX_MINUTES);
      return new Task(name, program, List.copyOf(arguments), folder, List.copyOf(secrets), List.copyOf(watch),
        minutes.intValue());
    }

    private String path(Object value, String field) throws RunFailure {
      if (!(value instanceof String path))
        throw wrong("needs a " + field);
      check(path, field, MAX_PATH);
      if (SHARE.matcher(path).matches())
        throw wrong("has its " + field + " on a network share, which isn't allowed");
      if (!path.matches(windows ? "[A-Za-z]:[\\\\/].*" : "/.*"))
        throw wrong("needs a full path as its " + field + ", such as "
          + (windows ? "C:\\\\Users\\\\Ana\\\\keynest-tasks" : "/home/ana/keynest-tasks"));
      usable(path, "", field);
      return path;
    }

    private void usable(String folder, String file, String what) throws RunFailure {
      try {
        Path.of(folder).resolve(file);
      } catch (InvalidPathException impossible) {
        throw wrong("has a path as its " + what + " that no file can have");
      }
    }

    private List<String> texts(Object value, String field, int most) throws RunFailure {
      if (value == null)
        return List.of();
      if (!(value instanceof List<?> list))
        throw wrong("needs a list as its " + field);
      if (list.size() > most)
        throw wrong("has " + list.size() + " entries in " + field + ", and " + most + " are the most");
      List<String> texts = new ArrayList<>();
      for (Object one : list) {
        if (!(one instanceof String text))
          throw wrong("may hold only text in " + field);
        texts.add(text);
      }
      return texts;
    }

    /** The owner reads this text before allowing it, so nothing in it may hide. */
    private void check(String text, String what, int most) throws RunFailure {
      if (text.length() > most)
        throw wrong("has " + text.length() + " characters in its " + what + ", and " + most + " are the most");
      int place = 1;
      for (int at = 0; at < text.length(); place++) {
        int c = text.codePointAt(at);
        if (hidden(c))
          throw wrong(String.format("has a character in its %s that can't be seen: number %d, U+%04X", what, place, c));
        at += Character.charCount(c);
      }
    }

    private static boolean hidden(int c) {
      return switch (Character.getType(c)) {
        case Character.CONTROL, Character.FORMAT, Character.SURROGATE, Character.PRIVATE_USE, Character.UNASSIGNED,
          Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR -> true;
        case Character.SPACE_SEPARATOR -> c != ' ';
        default -> UNSEEN.matcher(Character.toString(c)).matches();
      };
    }

    private RunFailure wrong(String what) {
      return new RunFailure("in the task file, " + where + " " + what);
    }
  }
}
