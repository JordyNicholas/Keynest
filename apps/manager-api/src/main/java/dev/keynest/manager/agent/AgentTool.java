package dev.keynest.manager.agent;

import java.util.Arrays;
import java.util.Optional;

/** The three read-only tools (ADR-0044 §1). */
public enum AgentTool {
  BUILTIN_RULES("keynest_builtin_rules"), WEBSITE_RULES("keynest_website_rules"), STATUS("keynest_status");

  private final String wireName;

  AgentTool(String wireName) {
    this.wireName = wireName;
  }

  public String wireName() {
    return wireName;
  }

  public static Optional<AgentTool> named(String name) {
    return Arrays.stream(values()).filter(tool -> tool.wireName.equals(name)).findFirst();
  }
}
