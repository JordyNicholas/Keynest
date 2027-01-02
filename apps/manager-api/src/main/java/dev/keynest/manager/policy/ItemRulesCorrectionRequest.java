package dev.keynest.manager.policy;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.server.ResponseStatusException;

/**
 * Bounded, strict decoder for a correction (ADR-0046 §3). Spring's own reader would log a value it can't read, so this
 * one says only that the request is invalid (T11). A field left out says nothing.
 */
record ItemRulesCorrectionRequest(String itemRules, StatedRules stated) {
  static final int MAX_BYTES = 16 * 1024;
  private static final Set<String> FIELDS = Set.of("itemRules", "stated");
  private static final Set<String> STATED = Set.of("minLength", "maxLength", "uppercase", "lowercase", "digit",
    "symbol", "letterRequired", "digitOrSymbolRequired", "symbolsAllowed", "symbolsList", "requiredSymbolsList",
    "spaces", "maxConsecutive");
  private static final ObjectMapper JSON = new ObjectMapper(JsonFactory.builder()
    .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(4).maxStringLength(MAX_BYTES).build())
    .build()).enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
    .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

  static ItemRulesCorrectionRequest read(HttpServletRequest request) {
    try {
      if (request.getContentType() == null
        || !MediaType.APPLICATION_JSON.isCompatibleWith(MediaType.parseMediaType(request.getContentType())))
        throw invalid();
      byte[] bytes = request.getInputStream().readNBytes(MAX_BYTES + 1);
      if (bytes.length > MAX_BYTES)
        throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "invalid rules correction request");
      JsonNode body = JSON.readTree(bytes);
      onlyFields(body, FIELDS);
      JsonNode stated = body.get("stated");
      onlyFields(stated, STATED);
      return new ItemRulesCorrectionRequest(text(body, "itemRules", 2 * ItemRulesText.MAX_LENGTH),
        new StatedRules(true, count(stated, "minLength"), count(stated, "maxLength"),
          choice(stated, "uppercase", StatedRules.Use.ALLOWED), choice(stated, "lowercase", StatedRules.Use.ALLOWED),
          choice(stated, "digit", StatedRules.Use.ALLOWED), choice(stated, "symbol", StatedRules.Use.ALLOWED),
          flag(stated, "letterRequired"), flag(stated, "digitOrSymbolRequired"),
          choice(stated, "symbolsAllowed", StatedRules.Symbols.ANY), text(stated, "symbolsList", StatedRules.MAX_LIST),
          text(stated, "requiredSymbolsList", StatedRules.MAX_LIST),
          choice(stated, "spaces", StatedRules.Spaces.NOT_MENTIONED), count(stated, "maxConsecutive")));
    } catch (IOException | IllegalArgumentException refused) {
      throw invalid();
    }
  }

  private static ResponseStatusException invalid() {
    return new ResponseStatusException(HttpStatus.BAD_REQUEST, "invalid rules correction request");
  }

  private static void onlyFields(JsonNode object, Set<String> names) {
    if (object == null || !object.isObject())
      throw invalid();
    var fields = object.fieldNames();
    while (fields.hasNext()) {
      if (!names.contains(fields.next()))
        throw invalid();
    }
  }

  private static JsonNode value(JsonNode object, String name) {
    JsonNode value = object.get(name);
    return value == null || value.isNull() ? null : value;
  }

  private static String text(JsonNode object, String name, int max) {
    JsonNode value = value(object, name);
    if (value == null)
      return null;
    if (!value.isTextual() || value.textValue().length() > max)
      throw invalid();
    return value.textValue();
  }

  private static Integer count(JsonNode object, String name) {
    JsonNode value = value(object, name);
    if (value == null)
      return null;
    if (!value.isIntegralNumber() || !value.canConvertToInt())
      throw invalid();
    return value.intValue();
  }

  private static boolean flag(JsonNode object, String name) {
    JsonNode value = value(object, name);
    if (value != null && !value.isBoolean())
      throw invalid();
    return value != null && value.booleanValue();
  }

  /** One of the enum's names, or {@code unsaid} when the field is left out. */
  private static <E extends Enum<E>> E choice(JsonNode object, String name, E unsaid) {
    JsonNode value = value(object, name);
    if (value == null)
      return unsaid;
    if (!value.isTextual())
      throw invalid();
    return Enum.valueOf(unsaid.getDeclaringClass(), value.textValue());
  }
}
