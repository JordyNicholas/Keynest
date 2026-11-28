package dev.keynest.manager.api;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.StreamReadConstraints;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Arrays;
import java.io.IOException;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.server.ResponseStatusException;

/** Bounded streaming input. Raw token/password fields never enter generated toString or response DTOs. */
final class VerificationHttpInput implements AutoCloseable {
  enum Operation {
    REQUEST(Set.of("email"), 4096), ACTIVATE(Set.of("token", "newPassword"),
      400 * 1024), OWNER_REQUEST(Set.of("currentPassword"), 400 * 1024), CONFIRM(Set.of("token"), 4096);
    final Set<String> fields;
    final int maxBytes;
    Operation(Set<String> fields, int maxBytes) {
      this.fields = fields;
      this.maxBytes = maxBytes;
    }
  }
  private static final JsonFactory JSON = JsonFactory.builder()
    .streamReadConstraints(
      StreamReadConstraints.builder().maxNestingDepth(2).maxStringLength(32768).maxNameLength(64).build())
    .enable(com.fasterxml.jackson.core.StreamReadFeature.STRICT_DUPLICATE_DETECTION).build();
  final String email;
  final char[] token;
  final char[] password;
  private VerificationHttpInput(String email, char[] token, char[] password) {
    this.email = email;
    this.token = token;
    this.password = password;
  }

  static VerificationHttpInput read(HttpServletRequest request, Operation operation) {
    byte[] bytes = null;
    char[] token = null, password = null;
    boolean transferred = false;
    try {
      if (request.getQueryString() != null || request.getContentType() == null
        || !MediaType.APPLICATION_JSON.equalsTypeAndSubtype(MediaType.parseMediaType(request.getContentType())))
        throw invalid();
      bytes = request.getInputStream().readNBytes(operation.maxBytes + 1);
      if (bytes.length > operation.maxBytes)
        throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE);
      String email = null;
      int count = 0;
      try (JsonParser parser = JSON.createParser(bytes)) {
        if (parser.nextToken() != JsonToken.START_OBJECT)
          throw invalid();
        while (parser.nextToken() != JsonToken.END_OBJECT) {
          if (parser.currentToken() != JsonToken.FIELD_NAME)
            throw invalid();
          String name = parser.currentName();
          if (!operation.fields.contains(name) || parser.nextToken() != JsonToken.VALUE_STRING)
            throw invalid();
          int length = parser.getTextLength();
          if (name.equals("token") && length != 43)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "verification link unavailable");
          int max = name.equals("email") ? 320 : name.equals("token") ? 43 : 32768;
          if (length == 0 || length > max)
            throw invalid();
          char[] value = Arrays.copyOfRange(parser.getTextCharacters(), parser.getTextOffset(),
            parser.getTextOffset() + length);
          if (name.equals("email")) {
            email = new String(value);
            Arrays.fill(value, '\0');
          } else if (name.equals("token"))
            token = value;
          else
            password = value;
          count++;
        }
        if (count != operation.fields.size() || parser.nextToken() != null)
          throw invalid();
      }
      if (operation.fields.contains("token")
        && (token == null || token.length != 43 || VerificationTokenSyntax.invalid(token)))
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "verification link unavailable");
      transferred = true;
      return new VerificationHttpInput(email, token, password);
    } catch (ResponseStatusException fixed) {
      throw fixed;
    } catch (IOException | RuntimeException failure) {
      throw invalid();
    } finally {
      if (bytes != null)
        Arrays.fill(bytes, (byte) 0);
      if (!transferred) {
        clear(token);
        clear(password);
      }
    }
  }
  private static ResponseStatusException invalid() {
    return new ResponseStatusException(HttpStatus.BAD_REQUEST, "invalid verification request");
  }
  private static void clear(char[] value) {
    if (value != null)
      Arrays.fill(value, '\0');
  }
  @Override
  public void close() {
    clear(token);
    clear(password);
  }
  @Override
  public String toString() {
    return "VerificationHttpInput[redacted]";
  }

  private static final class VerificationTokenSyntax {
    static boolean invalid(char[] token) {
      for (char c : token)
        if (!((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-' || c == '_'))
          return true;
      return false;
    }
  }
}
