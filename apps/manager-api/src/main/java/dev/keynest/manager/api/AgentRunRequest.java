package dev.keynest.manager.api;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.keynest.manager.agentrun.AgentRunFailure;
import dev.keynest.manager.agentrun.AgentRunSteps;
import dev.keynest.manager.helper.AskPermissions;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.MediaType;

import static dev.keynest.manager.agentrun.AgentRunFailure.Code.*;

/**
 * Bounded decoder for the passkey steps of agent runs (ADR-0047 §4). The same fields name a step when its passkey challenge
 * is asked for and when it is confirmed; only the second has {@code passkey}. An unknown field is refused, so nobody can
 * send a password or a code here and think that it counted.
 */
final class AgentRunRequest {
  static final int MAX_BYTES = SecondFactorController.MAX_BYTES + 4096;
  private static final int NAME_MAX = 256;
  private static final int VARIABLE_MAX = 64;
  private static final int LOGINS_MAX = 5;
  private static final ObjectMapper JSON = new ObjectMapper(JsonFactory.builder()
    .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(2)
      .maxStringLength(SecondFactorController.PASSKEY_MAX).maxNameLength(VARIABLE_MAX).maxNumberLength(18).build())
    .build()).enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
    .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

  private final JsonNode body;

  private AgentRunRequest(JsonNode body) {
    this.body = body;
  }

  static AgentRunRequest read(HttpServletRequest request) {
    try {
      if (request.getQueryString() != null || request.getContentType() == null
        || !MediaType.APPLICATION_JSON.equalsTypeAndSubtype(MediaType.parseMediaType(request.getContentType())))
        throw invalid();
      if (request.getContentLengthLong() > MAX_BYTES)
        throw new AgentRunFailure(AGENT_RUN_REQUEST_TOO_LARGE);
      byte[] bytes = request.getInputStream().readNBytes(MAX_BYTES + 1);
      if (bytes.length > MAX_BYTES)
        throw new AgentRunFailure(AGENT_RUN_REQUEST_TOO_LARGE);
      JsonNode body = JSON.readTree(bytes);
      if (body == null || !body.isObject())
        throw invalid();
      return new AgentRunRequest(body);
    } catch (AgentRunFailure refused) {
      throw refused;
    } catch (IOException | RuntimeException unreadable) {
      throw invalid();
    }
  }

  /** The step an options request names, in {@code step}. */
  AgentRunSteps.Step<?> named() {
    return switch (text("step", 16)) {
      case "helper" -> helper(Set.of("step", "helper", "name"));
      case "task" -> task(id("task"), Set.of("step", "task", "version", "logins"));
      case "agent" -> agent(id("agent"), Set.of("step", "agent", "days"));
      case "run" -> run(id("run"), Set.of("step", "run", "version"));
      case null, default -> throw invalid();
    };
  }

  AgentRunSteps.StartHelper startHelper() {
    return helper(Set.of("helper", "name", "passkey"));
  }

  AgentRunSteps.AllowTask allowTask(UUID task) {
    return task(task, Set.of("version", "logins", "passkey"));
  }

  AgentRunSteps.LetAsk letAsk(UUID connection) {
    return agent(connection, Set.of("days", "passkey"));
  }

  AgentRunSteps.ApproveRun approveRun(UUID run) {
    return run(run, Set.of("version", "passkey"));
  }

  String passkey() {
    return text("passkey", SecondFactorController.PASSKEY_MAX);
  }

  /** Either an existing helper or the name of a new one. */
  private AgentRunSteps.StartHelper helper(Set<String> fields) {
    require(fields);
    String name = text("name", NAME_MAX);
    boolean existing = body.hasNonNull("helper");
    if (existing == (name != null))
      throw invalid();
    return new AgentRunSteps.StartHelper(existing ? id("helper") : null, name);
  }

  private AgentRunSteps.AllowTask task(UUID task, Set<String> fields) {
    require(fields);
    JsonNode chosen = body.get("logins");
    if (chosen == null || !chosen.isObject() || chosen.isEmpty() || chosen.size() > LOGINS_MAX)
      throw invalid();
    Map<String, UUID> logins = new HashMap<>();
    chosen.fields().forEachRemaining(one -> logins.put(one.getKey(), id(one.getValue())));
    return new AgentRunSteps.AllowTask(task, version(), logins);
  }

  private AgentRunSteps.ApproveRun run(UUID run, Set<String> fields) {
    require(fields);
    return new AgentRunSteps.ApproveRun(run, version());
  }

  private long version() {
    JsonNode version = body.get("version");
    if (version == null || !version.isIntegralNumber() || !version.canConvertToLong())
      throw invalid();
    return version.longValue();
  }

  private AgentRunSteps.LetAsk agent(UUID connection, Set<String> fields) {
    require(fields);
    JsonNode days = body.get("days");
    if (days == null || !days.isInt() || !AskPermissions.DAYS.contains(days.intValue()))
      throw invalid();
    return new AgentRunSteps.LetAsk(connection, days.intValue());
  }

  private void require(Set<String> allowed) {
    for (Iterator<String> names = body.fieldNames(); names.hasNext();)
      if (!allowed.contains(names.next()))
        throw invalid();
  }

  /** A string field, or {@code null} when it is absent or a JSON null. */
  private String text(String field, int max) {
    JsonNode value = body.get(field);
    if (value == null || value.isNull())
      return null;
    if (!value.isTextual() || value.textValue().length() > max)
      throw invalid();
    return value.textValue();
  }

  private UUID id(String field) {
    return id(body.get(field));
  }

  private static UUID id(JsonNode value) {
    UUID id = value == null || !value.isTextual() ? null : parse(value.textValue());
    if (id == null)
      throw invalid();
    return id;
  }

  /** {@code null} for anything but a UUID written in full. */
  static UUID parse(String text) {
    try {
      UUID id = UUID.fromString(text);
      return id.toString().equalsIgnoreCase(text) ? id : null;
    } catch (IllegalArgumentException notAnId) {
      return null;
    }
  }

  private static AgentRunFailure invalid() {
    return new AgentRunFailure(AGENT_RUN_INVALID_REQUEST);
  }

  /** Never the body: it may hold a passkey's answer. */
  @Override
  public String toString() {
    return "AgentRunRequest[redacted]";
  }
}
