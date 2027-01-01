package dev.keynest.manager.vault;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.springframework.http.MediaType;

/**
 * Bounded decoder for a breach check (ADR-0045 §5). Spring's own reader would log the refused value, such as a mistyped
 * day, so this one says only that the request is invalid (T11).
 */
final class VaultBreachRequest {
  private static final int MAX_BYTES = 16 * 1024;
  private static final Set<String> FIELDS = Set.of("sites", "companies", "lastDay");
  private static final ObjectMapper JSON = new ObjectMapper(JsonFactory.builder()
    .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(4).maxStringLength(MAX_BYTES).build())
    .build()).enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
    .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

  private VaultBreachRequest() {
  }

  static VaultBreachService.Search read(HttpServletRequest request) {
    try {
      if (request.getContentType() == null
        || !MediaType.APPLICATION_JSON.isCompatibleWith(MediaType.parseMediaType(request.getContentType())))
        throw new VaultBreachService.Invalid();
      byte[] bytes = request.getInputStream().readNBytes(MAX_BYTES + 1);
      if (bytes.length > MAX_BYTES)
        throw new VaultBreachService.Invalid();
      JsonNode body = JSON.readTree(bytes);
      if (body == null || !body.isObject())
        throw new VaultBreachService.Invalid();
      var fields = body.fieldNames();
      while (fields.hasNext()) {
        if (!FIELDS.contains(fields.next()))
          throw new VaultBreachService.Invalid();
      }
      return new VaultBreachService.Search(names(body.get("sites")), names(body.get("companies")),
        day(body.get("lastDay")));
    } catch (IOException | IllegalArgumentException | DateTimeException refused) {
      throw new VaultBreachService.Invalid();
    }
  }

  private static List<String> names(JsonNode list) {
    if (list == null || list.isNull())
      return List.of();
    if (!list.isArray())
      throw new VaultBreachService.Invalid();
    List<String> names = new ArrayList<>();
    for (JsonNode name : list) {
      if (!name.isTextual())
        throw new VaultBreachService.Invalid();
      names.add(name.textValue());
    }
    return names;
  }

  private static LocalDate day(JsonNode day) {
    if (day == null || day.isNull())
      return null;
    if (!day.isTextual())
      throw new VaultBreachService.Invalid();
    return LocalDate.parse(day.textValue());
  }
}
