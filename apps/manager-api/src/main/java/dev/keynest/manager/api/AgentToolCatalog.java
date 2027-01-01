package dev.keynest.manager.api;

import dev.keynest.manager.agent.AgentTool;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** The tools as {@code tools/list} describes them (ADR-0044 §1): fixed text, the same for every agent and owner. */
final class AgentToolCatalog {
  static final List<Map<String, Object>> TOOLS = Arrays.stream(AgentTool.values()).map(AgentToolCatalog::describe)
    .toList();

  private AgentToolCatalog() {
  }

  private static Map<String, Object> describe(AgentTool tool) {
    return switch (tool) {
      case BUILTIN_RULES -> tool(tool, "Keynest's built-in password rules",
        "The rules of each password policy built into Keynest, in plain words and, where possible, as a Password Rules "
          + "string. Takes no arguments. It does not say which rules an account uses.",
        none(), object(Map.of("policies", array(object(properties("id", type("string"), "rules", array(type("string")),
          "passwordRules", type("string", "null"), "notInPasswordRules", array(type("string"))))))));
      case WEBSITE_RULES -> tool(tool, "A website's published password rules",
        "The password rules a website publishes and its change-password page, from a fixed public list shipped with "
          + "Keynest. Give domain, such as example.com. The answer never says whether anyone has a login there.",
        object(Map.of("domain",
          Map.of("type", "string", "maxLength", 253, "description",
            "A plain lower-case host name, such as example.com"))),
        object(properties("listed", type("boolean"), "matchedDomain", type("string", "null"), "passwordRules",
          type("string", "null"), "minLength", type("integer", "null"), "maxLength", type("integer", "null"),
          "changePasswordPage", type("string", "null"), "listDate", type("string"))));
      case STATUS -> tool(tool, "What this Keynest offers agents",
        "Which tools exist, which MCP versions are answered, and what this connection can never do. Takes no arguments.",
        none(), object(properties("tools", array(type("string")), "protocolVersions", array(type("string")),
          "websiteListDate", type("string"), "limits", array(type("string")))));
    };
  }

  private static Map<String, Object> tool(AgentTool tool, String title, String description, Map<String, Object> input,
    Map<String, Object> output) {
    return properties("name", tool.wireName(), "title", title, "description", description, "inputSchema", input,
      "outputSchema", output, "annotations",
      properties("readOnlyHint", true, "destructiveHint", false, "idempotentHint", true, "openWorldHint", false));
  }

  private static Map<String, Object> none() {
    return properties("type", "object", "additionalProperties", false);
  }

  /** An object with exactly these properties, all required. */
  private static Map<String, Object> object(Map<String, Object> properties) {
    return properties("type", "object", "properties", properties, "required", List.copyOf(properties.keySet()),
      "additionalProperties", false);
  }

  private static Map<String, Object> array(Map<String, Object> items) {
    return properties("type", "array", "items", items);
  }

  private static Map<String, Object> type(String... types) {
    return Map.of("type", types.length == 1 ? types[0] : List.of(types));
  }

  private static Map<String, Object> properties(Object... pairs) {
    Map<String, Object> map = new LinkedHashMap<>();
    for (int i = 0; i < pairs.length; i += 2)
      map.put((String) pairs[i], pairs[i + 1]);
    return java.util.Collections.unmodifiableMap(map);
  }
}
