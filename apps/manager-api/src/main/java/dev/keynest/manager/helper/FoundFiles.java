package dev.keynest.manager.helper;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.util.Collections;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * What a helper found on its computer just now (ADR-0047 §5): the task's entry in the owner's file, and the SHA-256
 * fingerprint of the program and of every watched file. Two of them are equal only when nothing changed in between.
 */
public record FoundFiles(TaskEntry entry, String program, Map<String, String> watched) {
  private static final Pattern FINGERPRINT = Pattern.compile("[0-9a-f]{64}");

  /** @throws IllegalArgumentException with a fixed message when a fingerprint is missing, extra or not one */
  public FoundFiles {
    if (entry == null || !fingerprint(program) || watched == null
      || !watched.keySet().equals(new HashSet<>(entry.watch()))
      || !watched.values().stream().allMatch(FoundFiles::fingerprint))
      throw TaskEntry.refused();
    watched = Collections.unmodifiableMap(new TreeMap<>(watched));
  }

  /** {@code {"task": {...}, "program": "<hex>", "watched": {"<file>": "<hex>"}}} and nothing else. */
  public static FoundFiles read(byte[] body) {
    try {
      JsonNode root = TaskEntry.fields(TaskEntry.JSON.readTree(body), Set.of("task", "program", "watched"));
      return new FoundFiles(TaskEntry.read(root.get("task")), TaskEntry.text(root.get("program")),
        watched(root.get("watched")));
    } catch (IOException | RuntimeException unreadable) {
      // Never keep the cause: it may quote a path.
      throw TaskEntry.refused();
    }
  }

  /** The fingerprints alone, as a plan stores them beside its entry. */
  ObjectNode fingerprints() {
    ObjectNode node = TaskEntry.JSON.createObjectNode().put("program", program);
    ObjectNode files = node.putObject("watched");
    watched.forEach(files::put);
    return node;
  }

  static FoundFiles of(TaskEntry entry, JsonNode fingerprints) {
    return new FoundFiles(entry, TaskEntry.text(fingerprints.get("program")), watched(fingerprints.get("watched")));
  }

  /** No watched files may be left out of the body, but then the entry must have none. */
  private static Map<String, String> watched(JsonNode node) {
    Map<String, String> watched = new TreeMap<>();
    if (node == null)
      return watched;
    if (!node.isObject())
      throw TaskEntry.refused();
    node.fields().forEachRemaining(one -> watched.put(one.getKey(), TaskEntry.text(one.getValue())));
    return watched;
  }

  private static boolean fingerprint(String text) {
    return text != null && FINGERPRINT.matcher(text).matches();
  }

  @Override
  public String toString() {
    return "FoundFiles[redacted]";
  }
}
