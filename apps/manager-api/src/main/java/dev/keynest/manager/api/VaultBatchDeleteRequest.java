package dev.keynest.manager.api;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.keynest.manager.vault.VaultBatchDeleteFailure;
import dev.keynest.manager.vault.VaultBatchDeleteService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.MediaType;
import static dev.keynest.manager.vault.VaultBatchDeleteFailure.Code.*;

/** Bounded decoder for batch delete (#468). The account password is an owned char buffer, never a field in logs. */
final class VaultBatchDeleteRequest implements AutoCloseable {
  static final int MAX_BYTES = 64 * 1024;
  private static final ObjectMapper JSON = new ObjectMapper(JsonFactory.builder()
    .streamReadConstraints(
      StreamReadConstraints.builder().maxNestingDepth(4).maxStringLength(32768).maxNumberLength(10).build())
    .build()).enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
    .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
  private static final Set<String> FIELDS = Set.of("itemIds", "confirmCount", "accountPassword");
  final List<UUID> itemIds;
  final char[] accountPassword;

  private VaultBatchDeleteRequest(List<UUID> itemIds, char[] accountPassword) {
    this.itemIds = itemIds;
    this.accountPassword = accountPassword;
  }

  static VaultBatchDeleteRequest read(HttpServletRequest request) {
    byte[] bytes = null;
    char[] password = null;
    boolean success = false;
    try {
      if (request.getQueryString() != null || request.getContentType() == null
        || !MediaType.APPLICATION_JSON.isCompatibleWith(MediaType.parseMediaType(request.getContentType())))
        throw invalid();
      bytes = request.getInputStream().readNBytes(MAX_BYTES + 1);
      if (bytes.length > MAX_BYTES)
        throw new VaultBatchDeleteFailure(DELETE_REQUEST_TOO_LARGE);
      JsonNode body = JSON.readTree(bytes);
      if (body == null || !body.isObject() || body.size() != FIELDS.size())
        throw invalid();
      var names = body.fieldNames();
      while (names.hasNext())
        if (!FIELDS.contains(names.next()))
          throw invalid();
      JsonNode list = body.get("itemIds");
      if (!list.isArray() || list.isEmpty())
        throw invalid();
      if (list.size() > VaultBatchDeleteService.MAX_ITEMS)
        throw new VaultBatchDeleteFailure(DELETE_LIMIT_EXCEEDED);
      var ids = new LinkedHashSet<UUID>();
      for (JsonNode value : list) {
        if (!value.isTextual())
          throw invalid();
        String raw = value.textValue();
        UUID id = UUID.fromString(raw);
        if (!id.toString().equalsIgnoreCase(raw) || !ids.add(id))
          throw invalid();
      }
      // The count the owner confirmed must match the request exactly, so a stale or altered list is refused.
      JsonNode count = body.get("confirmCount");
      if (!count.isIntegralNumber() || !count.canConvertToInt() || count.intValue() != ids.size())
        throw invalid();
      JsonNode account = body.get("accountPassword");
      if (!account.isTextual() || account.textValue().isEmpty() || account.textValue().length() > 32768)
        throw invalid();
      password = account.textValue().toCharArray();
      var result = new VaultBatchDeleteRequest(List.copyOf(ids), password);
      success = true;
      return result;
    } catch (VaultBatchDeleteFailure expected) {
      throw expected;
    } catch (Exception ignored) {
      throw invalid();
    } finally {
      if (bytes != null)
        Arrays.fill(bytes, (byte) 0);
      if (!success && password != null)
        Arrays.fill(password, '\0');
    }
  }

  private static VaultBatchDeleteFailure invalid() {
    return new VaultBatchDeleteFailure(DELETE_INVALID_REQUEST);
  }

  @Override
  public void close() {
    if (accountPassword != null)
      Arrays.fill(accountPassword, '\0');
  }

  @Override
  public String toString() {
    return "VaultBatchDeleteRequest[redacted]";
  }
}
