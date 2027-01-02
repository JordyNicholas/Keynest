package dev.keynest.manager.helper;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.keynest.manager.runtoken.RunVariableNames;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * One command from the owner's task file (ADR-0047 §2), as a helper reported it. Checked when it arrives and again each
 * time it is opened. Its text is shown to the owner before they allow it, so nothing in it may hide or reorder what they
 * read: no control characters, line breaks, blanks other than a plain space, or characters that show as nothing. Letters of
 * scripts written from right to left are allowed, because folders have such names, and they can change the order in which
 * the text beside them shows. So whoever shows an entry sets each of its parts apart.
 */
public record TaskEntry(String name, String program, List<String> arguments, String folder, List<String> secrets,
  List<String> watch, int minutes) {
  public static final int MAX_TASKS = 20;
  static final int MAX_SECRETS = 5;
  static final int MAX_WATCHED = 50;
  static final int MAX_MINUTES = 120;
  static final int MAX_ARGUMENTS = 100;
  static final int MAX_PATH = 1024;
  static final int MAX_ARGUMENT = 4096;
  /** All arguments together, which keeps what an owner has to read, and a stored row, within reason. */
  static final int MAX_ARGUMENTS_TOTAL = 16 * 1024;
  private static final Pattern NAME = Pattern.compile("[a-z0-9-]{1,40}");
  /** Characters that show as nothing or as a blank but are in a class of letters, marks or symbols. */
  private static final Pattern UNSEEN = Pattern.compile("[\\u034F\\u115F\\u1160\\u17B4\\u17B5\\u180B-\\u180F\\u2800"
    + "\\u3164\\uFE00-\\uFE0F\\uFFA0\\uFFFC\\x{13441}\\x{13442}\\x{16FE4}\\x{1D159}\\x{E0000}-\\x{E0FFF}]");
  /** How a network share starts on Windows, which takes either slash. Reading one would reach another computer. */
  private static final Pattern SHARE = Pattern.compile("[/\\\\]{2}.*");
  /** A full path on Linux or macOS, or one on a drive on Windows. Never a relative path. */
  private static final Pattern FULL_PATH = Pattern.compile("/.*|[A-Za-z]:[\\\\/].*");
  private static final Set<String> FIELDS = Set.of("name", "program", "arguments", "folder", "secrets", "watch",
    "minutes");
  static final ObjectMapper JSON = new ObjectMapper(JsonFactory.builder()
    .streamReadConstraints(
      StreamReadConstraints.builder().maxNestingDepth(5).maxStringLength(MAX_ARGUMENT).maxNumberLength(4).build())
    .build()).enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
    .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

  /** @throws IllegalArgumentException with a fixed message when any part isn't allowed */
  public TaskEntry {
    if (name == null || !NAME.matcher(name).matches() || !fullPath(program) || !fullPath(folder) || arguments == null
      || arguments.size() > MAX_ARGUMENTS || secrets == null || secrets.isEmpty() || secrets.size() > MAX_SECRETS
      || watch == null || watch.size() > MAX_WATCHED || minutes < 1 || minutes > MAX_MINUTES)
      throw refused();
    arguments = List.copyOf(arguments);
    secrets = List.copyOf(secrets);
    watch = List.copyOf(watch);
    if (!arguments.stream().allMatch(argument -> plain(argument, MAX_ARGUMENT))
      || arguments.stream().mapToInt(String::length).sum() > MAX_ARGUMENTS_TOTAL
      || !watch.stream().allMatch(file -> !file.isEmpty() && plain(file, MAX_PATH) && !SHARE.matcher(file).matches())
      || !secrets.stream().allMatch(RunVariableNames::allowed) || new HashSet<>(secrets).size() != secrets.size()
      || new HashSet<>(watch).size() != watch.size())
      throw refused();
  }

  /** The whole list a helper reports: {@code {"tasks": [...]}}, with each name once. */
  public static List<TaskEntry> readAll(byte[] body) {
    try {
      JsonNode root = JSON.readTree(body);
      JsonNode list = fields(root, Set.of("tasks")).get("tasks");
      if (list == null || !list.isArray() || list.size() > MAX_TASKS)
        throw refused();
      List<TaskEntry> entries = new ArrayList<>();
      Set<String> names = new HashSet<>();
      for (JsonNode one : list) {
        TaskEntry entry = read(one);
        if (!names.add(entry.name()))
          throw refused();
        entries.add(entry);
      }
      return entries;
    } catch (IOException | RuntimeException unreadable) {
      // Never keep the cause: it may quote the command.
      throw refused();
    }
  }

  static TaskEntry read(JsonNode node) {
    fields(node, FIELDS);
    JsonNode minutes = node.get("minutes");
    if (minutes == null || !minutes.isInt())
      throw refused();
    return new TaskEntry(text(node.get("name")), text(node.get("program")), texts(node.get("arguments")),
      text(node.get("folder")), texts(node.get("secrets")), texts(node.get("watch")), minutes.intValue());
  }

  /** The same entry always gives the same text, because a passkey challenge is made for it. */
  ObjectNode toJson() {
    ObjectNode node = JSON.createObjectNode().put("name", name).put("program", program);
    arguments.forEach(node.putArray("arguments")::add);
    node.put("folder", folder);
    secrets.forEach(node.putArray("secrets")::add);
    watch.forEach(node.putArray("watch")::add);
    return node.put("minutes", minutes);
  }

  static byte[] bytes(JsonNode node) {
    try {
      return JSON.writeValueAsBytes(node);
    } catch (JsonProcessingException impossible) {
      throw new IllegalStateException("agent run details could not be written");
    }
  }

  /** Refuses anything but an object with these fields only. */
  static JsonNode fields(JsonNode node, Set<String> allowed) {
    if (node == null || !node.isObject())
      throw refused();
    for (Iterator<String> names = node.fieldNames(); names.hasNext();)
      if (!allowed.contains(names.next()))
        throw refused();
    return node;
  }

  /** A list may be left out, which is an empty one; anything else in it than text is refused. */
  private static List<String> texts(JsonNode list) {
    if (list == null)
      return List.of();
    if (!list.isArray())
      throw refused();
    List<String> texts = new ArrayList<>();
    for (JsonNode one : list)
      texts.add(text(one));
    return texts;
  }

  static String text(JsonNode node) {
    if (node == null || !node.isTextual())
      throw refused();
    return node.textValue();
  }

  private static boolean fullPath(String path) {
    return path != null && plain(path, MAX_PATH) && FULL_PATH.matcher(path).matches() && !SHARE.matcher(path).matches();
  }

  static boolean plain(String text, int max) {
    return text.length() <= max && !UNSEEN.matcher(text).find()
      && text.codePoints().noneMatch(c -> switch (Character.getType(c)) {
        case Character.CONTROL, Character.FORMAT, Character.SURROGATE, Character.PRIVATE_USE, Character.UNASSIGNED,
          Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR -> true;
        case Character.SPACE_SEPARATOR -> c != ' ';
        default -> false;
      });
  }

  static IllegalArgumentException refused() {
    return new IllegalArgumentException("agent run details not allowed");
  }

  /** Never the command: it may name private paths. */
  @Override
  public String toString() {
    return "TaskEntry[redacted]";
  }
}
