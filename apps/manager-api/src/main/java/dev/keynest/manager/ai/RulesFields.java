package dev.keynest.manager.ai;

import com.fasterxml.jackson.databind.JsonNode;
import dev.keynest.manager.policy.StatedRules;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * ADR-0039 §7: the schema a provider fills in from a site's pasted rule text, and the strict reader of its answer. The
 * provider never writes Password Rules; Keynest writes them from {@link StatedRules}.
 */
final class RulesFields {
  static final List<String> NAMES = List.of("rules_found", "min_length", "max_length", "uppercase", "lowercase",
    "digit", "symbol", "letter_of_either_case_required", "digit_or_symbol_required", "symbols_allowed", "symbols_list",
    "required_symbols_list", "spaces", "max_consecutive");

  private RulesFields() {
  }

  /** The strict JSON schema every adapter sends: every field required, no others, nullable where it can be absent. */
  static Map<String, Object> schema() {
    Map<String, Object> use = Map.of("type", "string", "enum", List.of("required", "allowed", "not_allowed"));
    Map<String, Object> count = Map.of("type", List.of("integer", "null"));
    Map<String, Object> list = Map.of("type", List.of("string", "null"));
    var properties = new LinkedHashMap<String, Object>();
    properties.put("rules_found", Map.of("type", "boolean"));
    properties.put("min_length", count);
    properties.put("max_length", count);
    properties.put("uppercase", use);
    properties.put("lowercase", use);
    properties.put("digit", use);
    properties.put("symbol", use);
    properties.put("letter_of_either_case_required", Map.of("type", "boolean"));
    properties.put("digit_or_symbol_required", Map.of("type", "boolean"));
    properties.put("symbols_allowed",
      Map.of("type", "string", "enum", List.of("any", "only_listed", "any_except_listed")));
    properties.put("symbols_list", list);
    properties.put("required_symbols_list", list);
    properties.put("spaces", Map.of("type", "string", "enum", List.of("allowed", "not_allowed", "not_mentioned")));
    properties.put("max_consecutive", count);
    return Map.of("type", "object", "properties", properties, "required", NAMES, "additionalProperties", false);
  }

  /**
   * Reads the provider's object. Anything not exactly the schema's shape, or holding the key, is refused as
   * {@code AI_INVALID_OUTPUT}.
   */
  static StatedRules read(JsonNode result, ProviderCredential credential) {
    if (result == null || !result.isObject() || result.size() != NAMES.size())
      throw invalid();
    for (String name : NAMES) {
      if (!result.has(name))
        throw invalid();
    }
    return new StatedRules(bool(result, "rules_found"), count(result, "min_length"), count(result, "max_length"),
      choice(result, "uppercase", StatedRules.Use.class), choice(result, "lowercase", StatedRules.Use.class),
      choice(result, "digit", StatedRules.Use.class), choice(result, "symbol", StatedRules.Use.class),
      bool(result, "letter_of_either_case_required"), bool(result, "digit_or_symbol_required"),
      choice(result, "symbols_allowed", StatedRules.Symbols.class), list(result, "symbols_list", credential),
      list(result, "required_symbols_list", credential), choice(result, "spaces", StatedRules.Spaces.class),
      count(result, "max_consecutive"));
  }

  private static AiFailure invalid() {
    return new AiFailure(AiFailure.Code.AI_INVALID_OUTPUT);
  }

  private static boolean bool(JsonNode result, String name) {
    JsonNode value = result.get(name);
    if (!value.isBoolean())
      throw invalid();
    return value.booleanValue();
  }

  private static Integer count(JsonNode result, String name) {
    JsonNode value = result.get(name);
    if (value.isNull())
      return null;
    if (!value.isIntegralNumber() || !value.canConvertToInt())
      throw invalid();
    return value.intValue();
  }

  private static <E extends Enum<E>> E choice(JsonNode result, String name, Class<E> type) {
    JsonNode value = result.get(name);
    if (!value.isTextual())
      throw invalid();
    for (E constant : type.getEnumConstants()) {
      if (constant.name().equalsIgnoreCase(value.textValue()))
        return constant;
    }
    throw invalid();
  }

  private static String list(JsonNode result, String name, ProviderCredential credential) {
    JsonNode value = result.get(name);
    if (value.isNull())
      return null;
    if (!value.isTextual() || value.textValue().length() > StatedRules.MAX_LIST
      || credential.appearsIn(value.textValue()))
      throw invalid();
    return value.textValue();
  }
}
