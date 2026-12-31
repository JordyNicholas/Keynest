package dev.keynest.manager.ai;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.Map;

/** ADR-0010: what every adapter asks for and accepts when it explains the policy; only the envelope differs. */
final class AiExplanation {
  private AiExplanation() {
  }

  /** One text field and nothing else. */
  static Map<String, Object> schema() {
    return Map.of("type", "object", "properties", Map.of("explanation", Map.of("type", "string")), "required",
      List.of("explanation"), "additionalProperties", false);
  }

  static String input(PolicyFacts facts) {
    try {
      return AiJson.MAPPER.writeValueAsString(facts);
    } catch (Exception ignored) {
      throw new AiFailure(AiFailure.Code.AI_UNAVAILABLE);
    }
  }

  /** The explanation, or {@code AI_INVALID_OUTPUT} for another shape, no text, too much of it, or the key in it. */
  static String read(JsonNode result, ProviderCredential credential) {
    if (result.size() != 1 || !result.path("explanation").isTextual())
      throw new AiFailure(AiFailure.Code.AI_INVALID_OUTPUT);
    String text = result.get("explanation").textValue();
    if (text.isBlank() || text.length() > 4000 || credential.appearsIn(text))
      throw new AiFailure(AiFailure.Code.AI_INVALID_OUTPUT);
    return text;
  }
}
