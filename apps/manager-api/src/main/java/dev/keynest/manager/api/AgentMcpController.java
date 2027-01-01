package dev.keynest.manager.api;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.keynest.manager.agent.AgentCaller;
import dev.keynest.manager.agent.AgentConnections;
import dev.keynest.manager.agent.AgentTool;
import dev.keynest.manager.agent.AgentTools;
import dev.keynest.manager.http.ApiPaths;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.regex.Pattern;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The MCP address (ADR-0044 §2): one JSON object in, one JSON object out. No streams and no server sessions.
 * {@link AgentGateFilter} has already proven the agent's token and counted the call. Two generations of the protocol are
 * told apart by the request: {@code initialize}, or the version header of 2025-11-25, means the older one, and everything
 * else is judged as 2026-07-28. Errors are fixed text and repeat nothing from the request but its ID.
 */
@RestController
public class AgentMcpController {
  static final String CURRENT = "2026-07-28";
  static final String OLDER = "2025-11-25";
  private static final int PARSE_ERROR = -32700;
  private static final int INVALID_REQUEST = -32600;
  private static final int UNKNOWN_METHOD = -32601;
  private static final int INVALID_PARAMS = -32602;
  private static final int HEADER_MISMATCH = -32020;
  private static final int UNSUPPORTED_VERSION = -32022;
  private static final String META = "io.modelcontextprotocol/";
  private static final Pattern DATE = Pattern.compile("\\d{4}-\\d{2}-\\d{2}");
  private static final int MAX_ID = 256;
  /** The tools change only with a release. */
  private static final int TTL_MILLIS = 3_600_000;
  private static final Map<String, Object> SERVER = Map.of("name", "keynest", "title", "Keynest", "version", "1");
  private static final String INSTRUCTIONS = "Public password rules only. This connection cannot read the Vault, and no "
    + "tool takes or returns a password. Never ask the person for a password to use with these tools.";
  private static final ObjectMapper JSON = JsonMapper
    .builder(com.fasterxml.jackson.core.JsonFactory.builder()
      .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(16).maxNameLength(256)
        .maxStringLength(AgentGateFilter.MAX_CALL_BYTES).maxNumberLength(32).build())
      .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build())
    .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();

  /** How many calls one API instance works on at once. */
  static final int AT_ONCE = 10;

  private final Semaphore running = new Semaphore(AT_ONCE);
  private final AgentTools tools;
  private final AgentConnections connections;

  public AgentMcpController(AgentTools tools, AgentConnections connections) {
    this.tools = tools;
    this.connections = connections;
  }

  @PostMapping(path = ApiPaths.MCP, produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<Object> answer(HttpServletRequest request) {
    JsonNode message;
    try {
      if (request.getContentType() == null
        || !MediaType.APPLICATION_JSON.equalsTypeAndSubtype(MediaType.parseMediaType(request.getContentType())))
        return error(415, null, INVALID_REQUEST, "The content type must be application/json");
      byte[] bytes = request.getInputStream().readNBytes(AgentGateFilter.MAX_CALL_BYTES + 1);
      if (bytes.length > AgentGateFilter.MAX_CALL_BYTES)
        return error(413, null, INVALID_REQUEST, "Request too large");
      message = JSON.readTree(bytes);
    } catch (IOException | RuntimeException unreadable) {
      return error(400, null, PARSE_ERROR, "Parse error");
    }
    // Only now, with the whole request here: an agent that sends slowly must not hold a place that others wait for.
    if (!running.tryAcquire())
      return ResponseEntity.status(429).cacheControl(CacheControl.noStore()).header("Retry-After", "1")
        .contentType(MediaType.APPLICATION_JSON)
        .body("{\"error\":\"rate_limit_exceeded\"}".getBytes(StandardCharsets.UTF_8));
    try {
      return respond(request, message);
    } finally {
      running.release();
    }
  }

  private ResponseEntity<Object> respond(HttpServletRequest request, JsonNode message) {
    if (message == null || !message.isObject() || !"2.0".equals(text(message, "jsonrpc"))
      || text(message, "method") == null || message.has("params") && !message.get("params").isObject())
      return error(400, null, INVALID_REQUEST, "Invalid request");
    JsonNode id = message.get("id");
    if (id != null && !(id.isTextual() && id.textValue().length() <= MAX_ID || id.isIntegralNumber()))
      return error(400, null, INVALID_REQUEST, "Invalid request");
    String method = text(message, "method");
    JsonNode params = message.has("params") ? message.get("params") : JSON.createObjectNode();
    List<String> version = Collections.list(request.getHeaders("MCP-Protocol-Version"));
    return method.equals("initialize") || version.equals(List.of(OLDER))
      ? older(request, id, method, params)
      : current(request, version, id, method, params);
  }

  // ---- 2026-07-28 ----------------------------------------------------------------------------------------------------

  private ResponseEntity<Object> current(HttpServletRequest request, List<String> version, JsonNode id, String method,
    JsonNode params) {
    if (id == null)
      // This version defines no notification from an agent over HTTP.
      return error(400, null, INVALID_REQUEST, "Invalid request");
    if (version.size() != 1)
      return error(400, id, HEADER_MISMATCH, "Header mismatch: MCP-Protocol-Version");
    if (!version.getFirst().equals(CURRENT)) {
      String asked = version.getFirst();
      return error(400, id, UNSUPPORTED_VERSION, "Unsupported protocol version",
        Map.of("supported", AgentTools.VERSIONS, "requested", DATE.matcher(asked).matches() ? asked : "unknown"));
    }
    JsonNode meta = params.path("_meta");
    String named = text(meta, META + "protocolVersion");
    if (named == null || !meta.path(META + "clientCapabilities").isObject())
      return error(400, id, INVALID_PARAMS, "Invalid params: _meta");
    if (!named.equals(CURRENT))
      return error(400, id, HEADER_MISMATCH, "Header mismatch: MCP-Protocol-Version");
    if (!method.equals(single(request, "Mcp-Method")))
      return error(400, id, HEADER_MISMATCH, "Header mismatch: Mcp-Method");
    if (method.equals("tools/call")
      && (text(params, "name") == null || !text(params, "name").equals(decoded(single(request, "Mcp-Name")))))
      return text(params, "name") == null
        ? error(400, id, INVALID_PARAMS, "Invalid params: name")
        : error(400, id, HEADER_MISMATCH, "Header mismatch: Mcp-Name");
    return switch (method) {
      case "server/discover" -> {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("supportedVersions", AgentTools.VERSIONS);
        result.put("capabilities", Map.of("tools", Map.of()));
        result.put("instructions", INSTRUCTIONS);
        yield complete(id, cached(result));
      }
      case "tools/list" -> params.has("cursor")
        ? error(400, id, INVALID_PARAMS, "Invalid params: cursor")
        : complete(id, cached(new LinkedHashMap<>(Map.of("tools", AgentToolCatalog.TOOLS))));
      case "tools/call" -> call(request, id, params, true);
      default -> error(404, id, UNKNOWN_METHOD, "Method not found");
    };
  }

  private static Map<String, Object> cached(Map<String, Object> result) {
    result.put("ttlMs", TTL_MILLIS);
    result.put("cacheScope", "public");
    return result;
  }

  private static ResponseEntity<Object> complete(JsonNode id, Map<String, Object> result) {
    Map<String, Object> full = new LinkedHashMap<>();
    full.put("resultType", "complete");
    full.putAll(result);
    full.put("_meta", Map.of(META + "serverInfo", SERVER));
    return result(id, full);
  }

  // ---- 2025-11-25 ----------------------------------------------------------------------------------------------------

  private ResponseEntity<Object> older(HttpServletRequest request, JsonNode id, String method, JsonNode params) {
    if (id == null)
      // Accepted and ignored: Keynest keeps no session that a notification could change.
      return ResponseEntity.accepted().cacheControl(CacheControl.noStore()).build();
    return switch (method) {
      case "initialize" -> {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("protocolVersion", OLDER);
        result.put("capabilities", Map.of("tools", Map.of()));
        result.put("serverInfo", SERVER);
        result.put("instructions", INSTRUCTIONS);
        yield result(id, result);
      }
      case "ping" -> result(id, Map.of());
      case "tools/list" -> params.has("cursor")
        ? error(200, id, INVALID_PARAMS, "Invalid params: cursor")
        : result(id, Map.of("tools", AgentToolCatalog.TOOLS));
      case "tools/call" -> call(request, id, params, false);
      default -> error(200, id, UNKNOWN_METHOD, "Method not found");
    };
  }

  // ---- calls ---------------------------------------------------------------------------------------------------------

  private ResponseEntity<Object> call(HttpServletRequest request, JsonNode id, JsonNode params, boolean current) {
    int refused = current ? 400 : 200;
    AgentTool tool = AgentTool.named(text(params, "name")).orElse(null);
    if (tool == null)
      return error(refused, id, INVALID_PARAMS, "Unknown tool");
    JsonNode arguments = params.get("arguments");
    if (arguments != null && !arguments.isObject())
      return error(refused, id, INVALID_PARAMS, "Invalid params: arguments");
    AgentCaller caller = AgentGateFilter.caller(request);
    if (connections.firstThisHour(caller, tool))
      request.setAttribute(SecurityEventFilter.AGENT_TOOL, tool.wireName());
    Map<String, Object> given = new LinkedHashMap<>();
    if (arguments != null)
      arguments.properties().forEach(entry -> given.put(entry.getKey(),
        entry.getValue().isTextual() ? entry.getValue().textValue() : entry.getValue()));
    AgentTools.Answer answer = tools.call(tool, given);
    Map<String, Object> result = new LinkedHashMap<>();
    result.put("content",
      List.of(Map.of("type", "text", "text", answer.error() == null ? json(answer.data()) : answer.error())));
    if (answer.error() == null)
      result.put("structuredContent", answer.data());
    result.put("isError", answer.error() != null);
    return current ? complete(id, result) : result(id, result);
  }

  // ---- messages ------------------------------------------------------------------------------------------------------

  private static ResponseEntity<Object> result(JsonNode id, Map<String, Object> result) {
    ObjectNode body = JSON.createObjectNode().put("jsonrpc", "2.0");
    body.set("id", id);
    body.set("result", JSON.valueToTree(result));
    return send(200, body);
  }

  private static ResponseEntity<Object> error(int status, JsonNode id, int code, String message) {
    return error(status, id, code, message, null);
  }

  private static ResponseEntity<Object> error(int status, JsonNode id, int code, String message,
    Map<String, Object> data) {
    ObjectNode body = JSON.createObjectNode().put("jsonrpc", "2.0");
    body.set("id", id == null ? JSON.nullNode() : id);
    ObjectNode error = body.putObject("error").put("code", code).put("message", message);
    if (data != null)
      error.set("data", JSON.valueToTree(data));
    return send(status, body);
  }

  /** Written here, so what the agent gets is exactly this text whatever the application's JSON settings are. */
  private static ResponseEntity<Object> send(int status, ObjectNode body) {
    return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).contentType(MediaType.APPLICATION_JSON)
      .body(json(body).getBytes(StandardCharsets.UTF_8));
  }

  private static String json(Object value) {
    try {
      return JSON.writeValueAsString(value);
    } catch (JsonProcessingException impossible) {
      throw new IllegalStateException("Agent answer could not be written");
    }
  }

  private static String text(JsonNode node, String name) {
    JsonNode value = node.get(name);
    return value != null && value.isTextual() ? value.textValue() : null;
  }

  /** The header's one value, or {@code null} when it is missing or sent twice. */
  private static String single(HttpServletRequest request, String name) {
    List<String> values = Collections.list(request.getHeaders(name));
    return values.size() == 1 ? values.getFirst() : null;
  }

  /** A name that isn't plain ASCII arrives as {@code =?base64?…?=}. */
  private static String decoded(String header) {
    if (header == null || !header.startsWith("=?base64?") || !header.endsWith("?=") || header.length() < 11)
      return header;
    try {
      return new String(Base64.getDecoder().decode(header.substring(9, header.length() - 2)), StandardCharsets.UTF_8);
    } catch (IllegalArgumentException malformed) {
      return null;
    }
  }
}
