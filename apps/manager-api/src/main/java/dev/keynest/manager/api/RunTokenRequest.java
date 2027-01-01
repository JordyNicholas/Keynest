package dev.keynest.manager.api;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.keynest.manager.auth.secondfactor.SecondFactorService;
import dev.keynest.manager.run.RunTokenFailure;
import dev.keynest.manager.run.RunTokenService;
import dev.keynest.manager.runtoken.RunTokenDetails;
import dev.keynest.manager.runtoken.RunVariableNames;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.MediaType;

import static dev.keynest.manager.run.RunTokenFailure.Code.*;

/** Bounded decoder for making a run token (ADR-0043 §5). The account password is an owned char buffer, never logged. */
final class RunTokenRequest implements AutoCloseable {
  static final int MAX_BYTES = 256 * 1024;
  private static final int PASSWORD_MAX = 32768;
  private static final ObjectMapper JSON = new ObjectMapper(JsonFactory.builder()
    .streamReadConstraints(
      StreamReadConstraints.builder().maxNestingDepth(4).maxStringLength(PASSWORD_MAX).maxNumberLength(4).build())
    .build()).enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
    .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
  private static final Set<String> FIELDS = Set.of("name", "expiresInDays", "variables", "password", "code", "passkey");
  private static final Set<String> VARIABLE_FIELDS = Set.of("name", "itemId");
  final RunTokenDetails details;
  final int days;
  final char[] password;
  final SecondFactorService.Proof answer;

  private RunTokenRequest(RunTokenDetails details, int days, char[] password, SecondFactorService.Proof answer) {
    this.details = details;
    this.days = days;
    this.password = password;
    this.answer = answer;
  }

  static RunTokenRequest read(HttpServletRequest request) {
    byte[] bytes = null;
    try {
      if (request.getQueryString() != null || request.getContentType() == null
        || !MediaType.APPLICATION_JSON.equalsTypeAndSubtype(MediaType.parseMediaType(request.getContentType())))
        throw invalid();
      bytes = request.getInputStream().readNBytes(MAX_BYTES + 1);
      if (bytes.length > MAX_BYTES)
        throw new RunTokenFailure(RUN_TOKEN_REQUEST_TOO_LARGE);
      JsonNode body = JSON.readTree(bytes);
      requireFields(body, FIELDS);
      JsonNode days = body.get("expiresInDays");
      if (days == null || !days.isInt() || !RunTokenService.LIFETIMES.contains(days.intValue()))
        throw invalid();
      String name = text(body, "name", RunTokenDetails.MAX_NAME);
      var details = new RunTokenDetails(name == null ? null : name.strip(), variables(body.get("variables")));
      String code = text(body, "code", 6);
      String passkey = text(body, "passkey", SecondFactorController.PASSKEY_MAX);
      if (code != null && !code.matches("[0-9]{6}") || code != null && passkey != null)
        throw invalid();
      String password = text(body, "password", PASSWORD_MAX);
      if (password == null || password.isEmpty())
        throw invalid();
      return new RunTokenRequest(details, days.intValue(), password.toCharArray(),
        new SecondFactorService.Proof(code, null, passkey));
    } catch (RunTokenFailure refused) {
      throw refused;
    } catch (IOException | RuntimeException ignored) {
      throw invalid();
    } finally {
      if (bytes != null)
        Arrays.fill(bytes, (byte) 0);
    }
  }

  private static List<RunTokenDetails.Variable> variables(JsonNode list) {
    if (list == null || !list.isArray() || list.isEmpty() || list.size() > RunTokenDetails.MAX_ITEMS)
      throw invalid();
    List<RunTokenDetails.Variable> variables = new ArrayList<>();
    for (JsonNode entry : list) {
      requireFields(entry, VARIABLE_FIELDS);
      String name = text(entry, "name", 256);
      if (!RunVariableNames.allowed(name))
        throw new RunTokenFailure(RUN_TOKEN_VARIABLE_REFUSED);
      String raw = text(entry, "itemId", 36);
      if (raw == null)
        throw invalid();
      UUID id = UUID.fromString(raw);
      if (!id.toString().equalsIgnoreCase(raw))
        throw invalid();
      variables.add(new RunTokenDetails.Variable(name, id));
    }
    return variables;
  }

  private static void requireFields(JsonNode object, Set<String> allowed) {
    if (object == null || !object.isObject())
      throw invalid();
    for (Iterator<String> names = object.fieldNames(); names.hasNext();)
      if (!allowed.contains(names.next()))
        throw invalid();
  }

  /** A string field, or {@code null} when it is absent or a JSON null. */
  private static String text(JsonNode object, String field, int max) {
    JsonNode value = object.get(field);
    if (value == null || value.isNull())
      return null;
    if (!value.isTextual() || value.textValue().length() > max)
      throw invalid();
    return value.textValue();
  }

  private static RunTokenFailure invalid() {
    return new RunTokenFailure(RUN_TOKEN_INVALID_REQUEST);
  }

  @Override
  public void close() {
    Arrays.fill(password, '\0');
  }

  @Override
  public String toString() {
    return "RunTokenRequest[redacted]";
  }
}
