package dev.keynest.manager.api;

import dev.keynest.manager.agent.AgentAddresses;
import dev.keynest.manager.agent.AgentConnections;
import dev.keynest.manager.agent.FormFields;
import dev.keynest.manager.http.ApiPaths;
import dev.keynest.manager.http.SecretBody;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * What an agent needs to connect (ADR-0044 §3): two fixed metadata documents, the exchange of a one-time code for a
 * token, and handing the token back. Only the authorization code grant with an S256 secret exists; there is no refresh
 * token, no client secret and no registration. Errors are OAuth's own codes and repeat nothing from the request.
 */
@RestController
public class AgentOAuthController {
  private final AgentAddresses addresses;
  private final AgentConnections connections;

  public AgentOAuthController(AgentAddresses addresses, AgentConnections connections) {
    this.addresses = addresses;
    this.connections = connections;
  }

  /** RFC 9728: whose tokens the MCP address takes. */
  @GetMapping(path = ApiPaths.MCP_METADATA, produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<Map<String, Object>> resource() {
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("resource", addresses.resource());
    body.put("authorization_servers", List.of(addresses.issuer()));
    body.put("scopes_supported", List.of(AgentAddresses.SCOPE));
    body.put("bearer_methods_supported", List.of("header"));
    return noStore(200, body);
  }

  /** RFC 8414: how approval works here. */
  @GetMapping(path = ApiPaths.AGENT_ISSUER_METADATA, produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<Map<String, Object>> issuer() {
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("issuer", addresses.issuer());
    body.put("authorization_endpoint", addresses.connectPage());
    body.put("token_endpoint", addresses.at(ApiPaths.AGENTS_TOKEN));
    body.put("revocation_endpoint", addresses.at(ApiPaths.AGENTS_REVOKE));
    body.put("response_types_supported", List.of("code"));
    body.put("grant_types_supported", List.of("authorization_code"));
    body.put("code_challenge_methods_supported", List.of("S256"));
    body.put("token_endpoint_auth_methods_supported", List.of("none"));
    body.put("revocation_endpoint_auth_methods_supported", List.of("none"));
    body.put("scopes_supported", List.of(AgentAddresses.SCOPE));
    body.put("authorization_response_iss_parameter_supported", true);
    body.put("client_id_metadata_document_supported", true);
    return noStore(200, body);
  }

  @PostMapping(path = ApiPaths.AGENTS_TOKEN, produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<Map<String, Object>> exchange(HttpServletRequest request) {
    // No agent has a secret here, so one that authenticates itself has mistaken this Keynest for another server.
    if (request.getHeaders("Authorization").hasMoreElements())
      return error("invalid_client");
    Form form = read(request);
    if (form.fields() == null)
      return form.tooLarge() ? noStore(413, Map.of("error", "request_too_large")) : error("invalid_request");
    var result = connections.exchange(form.fields());
    if (result.caller() != null)
      request.setAttribute(SecurityEventFilter.AGENT, result.caller());
    if (result.error() != null)
      return error(result.error().name().toLowerCase(Locale.ROOT));
    return noStore(200, SecretBody.of("access_token", result.token(), "token_type", "Bearer", "expires_in",
      result.expiresIn(), "scope", AgentAddresses.SCOPE));
  }

  /** RFC 7009: the answer is the same whether or not the token was a live one. */
  @PostMapping(path = ApiPaths.AGENTS_REVOKE, produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<Map<String, Object>> revoke(HttpServletRequest request) {
    Form form = read(request);
    if (form.tooLarge())
      return noStore(413, Map.of("error", "request_too_large"));
    if (form.fields() == null || form.fields().anyRepeated() || form.fields().get("token") == null)
      return error("invalid_request");
    connections.handBack(form.fields().get("token"))
      .ifPresent(caller -> request.setAttribute(SecurityEventFilter.AGENT, caller));
    return noStore(200, Map.of());
  }

  private record Form(FormFields fields, boolean tooLarge) {
  }

  private static Form read(HttpServletRequest request) {
    byte[] bytes = null;
    try {
      if (request.getContentType() == null || request.getQueryString() != null || !MediaType.APPLICATION_FORM_URLENCODED
        .equalsTypeAndSubtype(MediaType.parseMediaType(request.getContentType())))
        return new Form(null, false);
      bytes = request.getInputStream().readNBytes(AgentGateFilter.MAX_FORM_BYTES + 1);
      if (bytes.length > AgentGateFilter.MAX_FORM_BYTES)
        return new Form(null, true);
      Optional<FormFields> fields = FormFields.parse(new String(bytes, StandardCharsets.ISO_8859_1));
      return new Form(fields.orElse(null), false);
    } catch (IOException | RuntimeException unreadable) {
      return new Form(null, false);
    } finally {
      if (bytes != null)
        Arrays.fill(bytes, (byte) 0);
    }
  }

  private static ResponseEntity<Map<String, Object>> error(String code) {
    return noStore(400, Map.of("error", code));
  }

  private static ResponseEntity<Map<String, Object>> noStore(int status, Map<String, Object> body) {
    return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).header("Pragma", "no-cache").body(body);
  }
}
