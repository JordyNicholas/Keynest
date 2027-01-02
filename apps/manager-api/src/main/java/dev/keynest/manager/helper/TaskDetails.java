package dev.keynest.manager.helper;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.util.Collections;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/**
 * What a task's row seals (ADR-0047 §2): its entry and, once the owner allowed it, the Vault item each variable gets its
 * secret from. {@code logins} is empty for a task that was never allowed.
 */
record TaskDetails(TaskEntry entry, Map<String, UUID> logins) {
  TaskDetails {
    if (entry == null || logins == null || !logins.isEmpty() && !complete(entry, logins))
      throw TaskEntry.refused();
    logins = Collections.unmodifiableMap(new TreeMap<>(logins));
  }

  /** Whether every variable of the entry, and nothing else, has a login of its own. */
  static boolean complete(TaskEntry entry, Map<String, UUID> logins) {
    return logins.keySet().equals(Set.copyOf(entry.secrets())) && logins.values().stream().noneMatch(Objects::isNull)
      && new HashSet<>(logins.values()).size() == logins.size();
  }

  byte[] toBytes() {
    ObjectNode root = TaskEntry.JSON.createObjectNode();
    root.set("entry", entry.toJson());
    ObjectNode chosen = root.putObject("logins");
    logins.forEach((variable, item) -> chosen.put(variable, item.toString()));
    return TaskEntry.bytes(root);
  }

  static TaskDetails fromBytes(byte[] bytes) {
    try {
      JsonNode root = TaskEntry.JSON.readTree(bytes);
      Map<String, UUID> logins = new TreeMap<>();
      root.path("logins").fields()
        .forEachRemaining(one -> logins.put(one.getKey(), UUID.fromString(one.getValue().asText())));
      return new TaskDetails(TaskEntry.read(root.get("entry")), logins);
    } catch (IOException | RuntimeException unreadable) {
      // Never keep the cause: it may quote the details.
      throw TaskEntry.refused();
    }
  }

  @Override
  public String toString() {
    return "TaskDetails[redacted]";
  }
}
