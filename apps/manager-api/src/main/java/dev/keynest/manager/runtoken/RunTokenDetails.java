package dev.keynest.manager.runtoken;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * What a run token covers (ADR-0043 §3): its name and, for each item, the variable that gets the item's secret. Checked
 * when a token is made and again each time it is opened. Never changed afterwards.
 */
public record RunTokenDetails(String name, List<Variable> variables) {
  public static final int MAX_ITEMS = 25;
  public static final int MAX_NAME = 64;
  private static final ObjectMapper JSON = new ObjectMapper();

  /** One variable and the item whose secret it gets. */
  public record Variable(String name, UUID itemId) {
    @Override
    public String toString() {
      return "RunVariable[redacted]";
    }
  }

  /**
   * @throws IllegalArgumentException when the name, a variable name or the number of items is not allowed, or when a
   *                                  variable or an item comes twice
   */
  public RunTokenDetails {
    if (!nameAllowed(name) || variables == null || variables.isEmpty() || variables.size() > MAX_ITEMS)
      throw new IllegalArgumentException("run token details not allowed");
    variables = List.copyOf(variables);
    Set<String> names = new HashSet<>();
    Set<UUID> items = new HashSet<>();
    for (Variable variable : variables)
      if (!RunVariableNames.allowed(variable.name()) || variable.itemId() == null || !names.add(variable.name())
        || !items.add(variable.itemId()))
        throw new IllegalArgumentException("run token details not allowed");
  }

  /** 1 to 64 characters, trimmed, with no control or invisible formatting characters. */
  public static boolean nameAllowed(String name) {
    return name != null && !name.isEmpty() && name.length() <= MAX_NAME && name.equals(name.strip())
      && name.codePoints().noneMatch(c -> Character.isISOControl(c) || Character.getType(c) == Character.FORMAT);
  }

  public List<UUID> itemIds() {
    return variables.stream().map(Variable::itemId).toList();
  }

  byte[] toJson() {
    var body = JSON.createObjectNode().put("name", name);
    var list = body.putArray("variables");
    variables
      .forEach(variable -> list.addObject().put("name", variable.name()).put("item", variable.itemId().toString()));
    try {
      return JSON.writeValueAsBytes(body);
    } catch (JsonProcessingException impossible) {
      throw new IllegalStateException("run token details could not be written");
    }
  }

  static RunTokenDetails fromJson(byte[] bytes) {
    try {
      JsonNode body = JSON.readTree(bytes);
      List<Variable> variables = new ArrayList<>();
      for (JsonNode variable : body.path("variables"))
        variables.add(new Variable(variable.path("name").textValue(), UUID.fromString(variable.path("item").asText())));
      return new RunTokenDetails(body.path("name").textValue(), variables);
    } catch (IOException | RuntimeException unreadable) {
      // Never keep the cause: it may quote the details.
      throw new IllegalArgumentException("run token details not readable");
    }
  }

  @Override
  public String toString() {
    return "RunTokenDetails[redacted]";
  }
}
