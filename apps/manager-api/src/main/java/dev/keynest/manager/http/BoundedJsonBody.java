package dev.keynest.manager.http;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.StreamReadFeature;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import org.springframework.http.MediaType;

/**
 * Bounded reader for small public JSON objects whose fields are all strings (#405). The declared length is checked
 * before reading, at most {@code maxBytes + 1} bytes are ever read (so chunked bodies are bounded too), only the
 * declared fields are accepted and each has its own length cap. A JSON {@code null} or absent field is returned as
 * {@code null} so callers keep their own missing-value semantics. Values never appear in exceptions or
 * {@code toString}.
 */
public final class BoundedJsonBody {
  private static final JsonFactory JSON = JsonFactory.builder()
    // Nesting and name limits apply here; string length is bounded by the byte limit and the per-field caps.
    .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(1).maxNameLength(64).build())
    .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build();

  private BoundedJsonBody() {
  }

  /** Why a body was refused; callers map it to their own fixed status and code. */
  public enum Rejection {
    TOO_LARGE, INVALID
  }

  /** Carries only the rejection kind: no body content, field name or parser message. */
  public static final class Rejected extends RuntimeException {
    private static final long serialVersionUID = 1L;
    private final Rejection rejection;

    Rejected(Rejection rejection) {
      super(rejection.name(), null, false, false);
      this.rejection = rejection;
    }

    public Rejection rejection() {
      return rejection;
    }
  }

  /**
   * Reads a JSON object containing only fields named in {@code maxLengths} (each a string, {@code null} or absent).
   *
   * @throws Rejected TOO_LARGE above {@code maxBytes}; INVALID for a missing or non-JSON content type, malformed
   *           or non-object JSON, nesting, unknown or duplicate fields, non-string values or over-long values
   */
  public static Map<String, String> read(HttpServletRequest request, int maxBytes, Map<String, Integer> maxLengths) {
    return read(request, maxBytes, maxLengths, java.util.Set.of());
  }

  /**
   * As {@link #read(HttpServletRequest, int, Map)}, and the fields named in {@code booleans} take a JSON {@code true}
   * or {@code false} (returned as the text {@code "true"} or {@code "false"}) instead of a string.
   */
  public static Map<String, String> read(HttpServletRequest request, int maxBytes, Map<String, Integer> maxLengths,
    java.util.Set<String> booleans) {
    byte[] bytes = null;
    try {
      if (request.getContentLengthLong() > maxBytes)
        throw new Rejected(Rejection.TOO_LARGE);
      if (request.getContentType() == null
        || !MediaType.APPLICATION_JSON.equalsTypeAndSubtype(MediaType.parseMediaType(request.getContentType())))
        throw new Rejected(Rejection.INVALID);
      bytes = request.getInputStream().readNBytes(maxBytes + 1);
      if (bytes.length > maxBytes)
        throw new Rejected(Rejection.TOO_LARGE);
      Map<String, String> values = new HashMap<>();
      try (JsonParser parser = JSON.createParser(bytes)) {
        if (parser.nextToken() != JsonToken.START_OBJECT)
          throw new Rejected(Rejection.INVALID);
        while (parser.nextToken() != JsonToken.END_OBJECT) {
          String name = parser.currentName();
          JsonToken value = parser.nextToken();
          if (booleans.contains(name)) {
            if (value != JsonToken.VALUE_TRUE && value != JsonToken.VALUE_FALSE || values.containsKey(name))
              throw new Rejected(Rejection.INVALID);
            values.put(name, Boolean.toString(value == JsonToken.VALUE_TRUE));
            continue;
          }
          Integer max = maxLengths.get(name);
          if (max == null || (value != JsonToken.VALUE_STRING && value != JsonToken.VALUE_NULL))
            throw new Rejected(Rejection.INVALID);
          if (value == JsonToken.VALUE_STRING) {
            if (parser.getTextLength() > max)
              throw new Rejected(Rejection.INVALID);
            values.put(name, parser.getText());
          }
        }
        if (parser.nextToken() != null)
          throw new Rejected(Rejection.INVALID);
      }
      return values;
    } catch (Rejected rejected) {
      throw rejected;
    } catch (IOException | RuntimeException failure) {
      throw new Rejected(Rejection.INVALID);
    } finally {
      if (bytes != null)
        Arrays.fill(bytes, (byte) 0);
    }
  }
}
