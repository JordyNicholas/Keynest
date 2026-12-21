package dev.keynest.manager.api;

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
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** Explicit lifecycle body reader. Call only after admission and, except bootstrap, maintained CSRF. */
final class BrowserHttpInput implements AutoCloseable {
  enum Shape {
    EMPTY(Set.of(), 256), LOGIN(Set.of("email", "password"), 400 * 1024), REVOKE(Set.of("currentPassword"),
      400 * 1024), PASSWORD(Set.of("currentPassword", "newPassword"), 400 * 1024),
    /**
     * ADR-0033 §2: the current password, with at most one of a code, a recovery code and a passkey response
     * (ADR-0034, the JSON of {@code PublicKeyCredential.toJSON()} as a string).
     */
    UNLOCK(Set.of("currentPassword", "code", "recoveryCode", "passkey"), 400 * 1024, Set.of("currentPassword"),
      Set.of("currentPassword", "code"), Set.of("currentPassword", "recoveryCode"),
      Set.of("currentPassword", "passkey")),
    /** The sign-in code step (ADR-0029): the challenge with exactly one of a code, a recovery code and a passkey. */
    SECOND_FACTOR(Set.of("challenge", "code", "recoveryCode", "passkey"), 20 * 1024, Set.of("challenge", "code"),
      Set.of("challenge", "recoveryCode"), Set.of("challenge", "passkey")),
    /** ADR-0034 §5: the step a passkey check is for. */
    PASSKEY_CHECK(Set.of("purpose"), 256);
    final Set<String> fields;
    final int maxBytes;
    private final Set<Set<String>> accepted;
    Shape(Set<String> fields, int maxBytes) {
      this(fields, maxBytes, fields);
    }
    @SafeVarargs
    Shape(Set<String> fields, int maxBytes, Set<String>... accepted) {
      this.fields = fields;
      this.maxBytes = maxBytes;
      this.accepted = Set.of(accepted);
    }
    boolean accepts(Set<String> present) {
      return accepted.contains(present);
    }
  }
  private static final JsonFactory JSON = JsonFactory.builder().streamReadConstraints(StreamReadConstraints.builder()
    .maxNestingDepth(2).maxStringLength(32768).maxNameLength(32).maxNumberLength(10).build())
    .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build();
  /** ADR-0034: one passkey response, the same cap as the account routes. */
  static final int PASSKEY_MAX = 16 * 1024;
  private final Map<String, char[]> values;
  private boolean closed;
  private BrowserHttpInput(Map<String, char[]> values) {
    this.values = values;
  }

  static BrowserHttpInput read(HttpServletRequest request, Shape shape) {
    byte[] bytes = null;
    var values = new HashMap<String, char[]>();
    boolean transferred = false;
    try {
      if (request == null || shape == null || request.getQueryString() != null)
        throw invalid(400);
      BrowserHttpAdmission.requireJson(request.getContentType());
      if (request.getContentLengthLong() > shape.maxBytes)
        throw invalid(413);
      bytes = request.getInputStream().readNBytes(shape.maxBytes + 1);
      if (bytes.length > shape.maxBytes)
        throw invalid(413);
      // Reject invalid UTF-8 instead of letting a decoder substitute characters in credentials.
      var decoded = java.nio.charset.StandardCharsets.UTF_8.newDecoder()
        .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
        .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT).decode(java.nio.ByteBuffer.wrap(bytes));
      for (int index = 0; index < decoded.limit(); index++)
        decoded.put(index, '\0');
      try (JsonParser parser = JSON.createParser(bytes)) {
        if (parser.nextToken() != JsonToken.START_OBJECT)
          throw invalid(400);
        while (parser.nextToken() != JsonToken.END_OBJECT) {
          if (parser.currentToken() != JsonToken.FIELD_NAME)
            throw invalid(400);
          String name = parser.currentName();
          if (!shape.fields.contains(name) || parser.nextToken() != JsonToken.VALUE_STRING)
            throw invalid(400);
          int size = parser.getTextLength();
          if (size == 0 || size > ("email".equals(name) ? 320 : "passkey".equals(name) ? PASSKEY_MAX : 32768))
            throw invalid(400);
          char[] value = Arrays.copyOfRange(parser.getTextCharacters(), parser.getTextOffset(),
            parser.getTextOffset() + size);
          if (values.putIfAbsent(name, value) != null) {
            Arrays.fill(value, '\0');
            throw invalid(400);
          }
          for (int i = 0; i < value.length; i++) {
            if (Character.isHighSurrogate(value[i])) {
              if (++i == value.length || !Character.isLowSurrogate(value[i]))
                throw invalid(400);
            } else if (Character.isLowSurrogate(value[i]))
              throw invalid(400);
          }
        }
        if (!shape.accepts(values.keySet()) || parser.nextToken() != null)
          throw invalid(400);
      }
      transferred = true;
      return new BrowserHttpInput(values);
    } catch (ResponseStatusException fixed) {
      throw fixed;
    } catch (IOException | RuntimeException failure) {
      throw invalid(400);
    } finally {
      if (bytes != null)
        Arrays.fill(bytes, (byte) 0);
      if (!transferred)
        values.values().forEach(value -> Arrays.fill(value, '\0'));
    }
  }

  /** Caller must not retain the borrowed array. Existing password use cases consume it on every exit. */
  char[] value(String name) {
    if (closed || !values.containsKey(name))
      throw new IllegalStateException("Browser request value unavailable");
    return values.get(name);
  }
  /** The named value as a string, or {@code null} when the accepted body left it out. */
  String optional(String name) {
    if (closed)
      throw new IllegalStateException("Browser request value unavailable");
    char[] value = values.get(name);
    return value == null ? null : new String(value);
  }
  BrowserSignInComponents.Credentials credentials() {
    return new BrowserSignInComponents.Credentials(new String(value("email")), new String(value("password")));
  }
  private static ResponseStatusException invalid(int status) {
    return new ResponseStatusException(HttpStatus.valueOf(status), "invalid browser body");
  }
  @Override
  public void close() {
    values.values().forEach(value -> Arrays.fill(value, '\0'));
    closed = true;
  }
  @Override
  public String toString() {
    return "BrowserHttpInput[redacted]";
  }
}
