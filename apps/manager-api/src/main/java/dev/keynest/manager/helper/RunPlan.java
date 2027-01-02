package dev.keynest.manager.helper;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.time.Instant;
import java.util.Collections;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Exactly what one run is (ADR-0047 §5), as its row seals it. The plan has the shape of an RFC 9396 {@code
 * authorization_details} entry, and Keynest writes all of it: the agent named only the task. Beside the plan stand the names
 * that the approval and the receipt show.
 *
 * @param address the address of this Keynest
 * @param session the digest of the helper's session, in hexadecimal
 * @param files   {@code null} until the helper reported them, and the owner can't approve before that
 * @param exit    the command's exit code once it ended, when it was 0 to 255; {@code null} otherwise
 */
public record RunPlan(String address, UUID task, long taskVersion, String session, TaskEntry entry,
  Map<String, Login> logins, FoundFiles files, String agent, Instant agentConnectedAt, String helper,
  Instant helperStartedAt, Integer exit) {
  private static final String TYPE = "keynest_agent_run";

  /** A login as it was when the agent asked. Any change to its content changes one of the last two. */
  public record Login(UUID item, String title, long generation, Instant changedAt) {
    @Override
    public String toString() {
      return "PlannedLogin[redacted]";
    }
  }

  public RunPlan {
    if (address == null || task == null || session == null || entry == null || logins == null
      || !logins.keySet().equals(java.util.Set.copyOf(entry.secrets())) || files != null && !files.entry().equals(entry)
      || agent == null || agentConnectedAt == null || helper == null || helperStartedAt == null
      || exit != null && (exit < 0 || exit > 255))
      throw TaskEntry.refused();
    logins = Collections.unmodifiableMap(new TreeMap<>(logins));
  }

  RunPlan with(FoundFiles found) {
    return new RunPlan(address, task, taskVersion, session, entry, logins, found, agent, agentConnectedAt, helper,
      helperStartedAt, exit);
  }

  RunPlan ended(Integer code) {
    return new RunPlan(address, task, taskVersion, session, entry, logins, files, agent, agentConnectedAt, helper,
      helperStartedAt, code);
  }

  /** The same plan always gives the same bytes, because a passkey challenge is made for them. */
  byte[] toBytes() {
    ObjectNode root = TaskEntry.JSON.createObjectNode();
    ObjectNode plan = root.putObject("plan").put("type", TYPE);
    plan.putArray("locations").add(address);
    plan.putArray("actions").add("run");
    plan.put("identifier", task.toString()).put("version", Long.toString(taskVersion)).put("session", session);
    plan.set("entry", entry.toJson());
    ObjectNode chosen = plan.putObject("logins");
    logins.forEach(
      (variable, login) -> chosen.putObject(variable).put("item", login.item().toString()).put("title", login.title())
        .put("generation", Long.toString(login.generation())).put("changedAt", login.changedAt().toString()));
    if (files != null)
      plan.set("files", files.fingerprints());
    root.put("agent", agent).put("agentConnectedAt", agentConnectedAt.toString()).put("helper", helper)
      .put("helperStartedAt", helperStartedAt.toString());
    if (exit != null)
      root.put("exit", exit);
    return TaskEntry.bytes(root);
  }

  static RunPlan fromBytes(byte[] bytes) {
    try {
      JsonNode root = TaskEntry.JSON.readTree(bytes);
      JsonNode plan = root.get("plan");
      if (!TYPE.equals(TaskEntry.text(plan.get("type"))))
        throw TaskEntry.refused();
      TaskEntry entry = TaskEntry.read(plan.get("entry"));
      Map<String, Login> logins = new TreeMap<>();
      plan.get("logins").fields().forEachRemaining(one -> {
        JsonNode login = one.getValue();
        logins.put(one.getKey(), new Login(UUID.fromString(text(login, "item")), text(login, "title"),
          Long.parseLong(text(login, "generation")), Instant.parse(text(login, "changedAt"))));
      });
      return new RunPlan(TaskEntry.text(plan.get("locations").get(0)), UUID.fromString(text(plan, "identifier")),
        Long.parseLong(text(plan, "version")), text(plan, "session"), entry, logins,
        plan.has("files") ? FoundFiles.of(entry, plan.get("files")) : null, text(root, "agent"),
        Instant.parse(text(root, "agentConnectedAt")), text(root, "helper"),
        Instant.parse(text(root, "helperStartedAt")), root.has("exit") ? root.get("exit").intValue() : null);
    } catch (IOException | RuntimeException unreadable) {
      // Never keep the cause: it may quote the plan.
      throw TaskEntry.refused();
    }
  }

  private static String text(JsonNode node, String field) {
    return TaskEntry.text(node.get(field));
  }

  @Override
  public String toString() {
    return "RunPlan[redacted]";
  }
}
