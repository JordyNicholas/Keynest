package dev.keynest.manager.api;

import dev.keynest.manager.agent.AgentAddresses;
import dev.keynest.manager.agent.AgentApprovals;
import dev.keynest.manager.agent.AgentCaller;
import dev.keynest.manager.agent.AgentConnections;
import dev.keynest.manager.agent.AgentRequests;
import dev.keynest.manager.auth.AuthenticatedSession;
import dev.keynest.manager.auth.RequestOwner;
import dev.keynest.manager.http.ApiPaths;
import dev.keynest.manager.http.BoundedJsonBody;
import dev.keynest.manager.http.SecretBody;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The owner's side of connected AI agents (ADR-0044 §2 and §4). Checking a request, approving it, and adding or removing
 * an agent by hand take a browser session; a bearer session may only list and disconnect, which takes access away. Every
 * address an agent is sent back to is built here, never by the page, and no answer holds a token.
 */
@RestController
public class AgentAccountController {
  private static final int PASSWORD_MAX = 32_768;
  private static final int CODE_MAX = 16;
  private static final int ADD_BYTES = 4096;
  private static final UUID NONE = new UUID(0, 0);

  private final AgentConnections connections;
  private final AgentRequests requests;
  private final AgentApprovals approvals;
  private final AgentAddresses addresses;

  public AgentAccountController(AgentConnections connections, AgentRequests requests, AgentApprovals approvals,
    AgentAddresses addresses) {
    this.connections = connections;
    this.requests = requests;
    this.approvals = approvals;
    this.addresses = addresses;
  }

  @GetMapping(path = ApiPaths.ACCOUNT_AGENTS, produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<Map<String, Object>> list(HttpServletRequest request) {
    UUID owner = RequestOwner.require(request).getId();
    var all = connections.list(owner);
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("address", addresses.resource());
    body.put("connections",
      all.stream().filter(one -> one.endedAt() == null).map(AgentAccountController::view).toList());
    body.put("past", all.stream().filter(one -> one.endedAt() != null).map(AgentAccountController::view).toList());
    body.put("added", connections.added(owner).stream().map(AgentAccountController::view).toList());
    return noStore(200, body);
  }

  /** Checks the query the approval page was opened with, and says what to show. Stores nothing. */
  @PostMapping(path = ApiPaths.ACCOUNT_AGENTS_CHECK, produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<Map<String, Object>> check(HttpServletRequest request) {
    UUID owner = RequestOwner.require(request).getId();
    if (RequestOwner.browserSession(request) == null)
      return error(403, "AGENT_BROWSER_SESSION_REQUIRED");
    Map<String, String> body;
    try {
      // Twice the query's own limit leaves room for JSON escapes.
      body = BoundedJsonBody.read(request, 2 * AgentRequests.MAX_QUERY + 64, Map.of("query", AgentRequests.MAX_QUERY));
    } catch (BoundedJsonBody.Rejected rejected) {
      return rejected(rejected);
    }
    var checked = requests.check(owner, body.get("query"));
    if (checked.request() == null)
      return notApprovable(checked);
    var asked = checked.request();
    // The address holds a value of the agent's own, which has no place in a log.
    return noStore(200,
      SecretBody.of("status", "ready", "agent", asked.agentName(), "known", asked.addedClient() == null, "returnsTo",
        asked.returnHost(), "onThisComputer", asked.onThisComputer(), "alreadyConnected",
        connections.live(owner, asked.clientId()), "days", AgentApprovals.DAYS, "cancel",
        requests.cancelLocation(asked)));
  }

  @PostMapping(path = ApiPaths.ACCOUNT_AGENTS_APPROVE, produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<Map<String, Object>> approve(HttpServletRequest request) {
    UUID owner = RequestOwner.require(request).getId();
    AuthenticatedSession browser = RequestOwner.browserSession(request);
    if (browser == null)
      return error(403, "AGENT_BROWSER_SESSION_REQUIRED");
    Map<String, String> body;
    try {
      body = BoundedJsonBody.read(request, SecondFactorController.MAX_BYTES + 2 * AgentRequests.MAX_QUERY,
        Map.of("query", AgentRequests.MAX_QUERY, "days", 2, "password", PASSWORD_MAX, "code", CODE_MAX, "passkey",
          SecondFactorController.PASSKEY_MAX));
    } catch (BoundedJsonBody.Rejected rejected) {
      return rejected(rejected);
    }
    String password = body.get("password");
    String code = body.get("code");
    String passkey = body.get("passkey");
    String days = body.get("days");
    if (password == null || password.isEmpty() || days == null || !days.matches("[0-9]{1,2}")
      || !AgentApprovals.DAYS.contains(Integer.valueOf(days)) || code != null && passkey != null
      || code != null && !code.matches("[0-9]{6}"))
      return error(400, "AGENT_INVALID_REQUEST");
    var checked = requests.check(owner, body.get("query"));
    if (checked.request() == null)
      return notApprovable(checked);
    char[] secret = password.toCharArray();
    AgentApprovals.Result result;
    try {
      result = approvals.approve(browser, checked.request(), Integer.parseInt(days), secret, code, passkey);
    } finally {
      Arrays.fill(secret, '\0');
    }
    return switch (result.outcome()) {
      case APPROVED -> {
        request.setAttribute(SecurityEventFilter.AGENT, new AgentCaller(result.connection(), owner));
        // The address holds the one-time code.
        yield noStore(200, SecretBody.of("status", "approved", "location", result.location()));
      }
      case WRONG_PASSWORD -> error(403, "AGENT_PASSWORD_INCORRECT");
      case WRONG_CODE -> error(403, "AGENT_CODE_INCORRECT");
      case WRONG_PASSKEY -> error(403, "AGENT_PASSKEY_INCORRECT");
      case CODE_ALREADY_USED -> error(403, "AGENT_CODE_ALREADY_USED");
      case PASSKEY_REQUIRED -> error(403, "AGENT_PASSKEY_REQUIRED");
      case SECOND_STEP_NEEDED -> error(403, "AGENT_SECOND_STEP_NEEDED");
      case CLOSED -> error(403, "AGENT_APPROVAL_CLOSED");
      case LIMITED -> PasswordAttemptsLimited.builder(result.retryAfter()).body(Map.of("error", "RATE_LIMITED"));
      case TOO_MANY -> error(409, "AGENT_TOO_MANY_CONNECTIONS");
      case SESSION_REQUIRED -> error(401, "AGENT_SESSION_ENDED");
      case INVALID -> error(400, "AGENT_INVALID_REQUEST");
      case BUSY -> error(503, "AGENT_PASSWORD_BUSY");
      case UNAVAILABLE -> error(503, "AGENT_FAILED");
    };
  }

  @PostMapping(path = ApiPaths.ACCOUNT_AGENT_DISCONNECT, produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<Map<String, Object>> disconnect(HttpServletRequest request, @PathVariable("id") String id) {
    UUID owner = RequestOwner.require(request).getId();
    UUID connection = id(id);
    switch (connections.disconnect(owner, connection)) {
      case NOT_FOUND -> {
        return error(404, "AGENT_NOT_FOUND");
      }
      // Its ending is recorded already; asking again must not fill the owner's activity.
      case ENDED_BEFORE -> {
      }
      case ENDED -> request.setAttribute(SecurityEventFilter.AGENT, new AgentCaller(connection, owner));
    }
    return noStore(200, Map.of("disconnected", true));
  }

  @PostMapping(path = ApiPaths.ACCOUNT_AGENTS_ADDED, produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<Map<String, Object>> add(HttpServletRequest request) {
    UUID owner = RequestOwner.require(request).getId();
    if (RequestOwner.browserSession(request) == null)
      return error(403, "AGENT_BROWSER_SESSION_REQUIRED");
    Map<String, String> body;
    try {
      body = BoundedJsonBody.read(request, ADD_BYTES, Map.of("name", 256, "returnAddress", 1024));
    } catch (BoundedJsonBody.Rejected rejected) {
      return rejected(rejected);
    }
    var result = connections.add(owner, body.get("name"), body.get("returnAddress"));
    if (result.error() == null)
      return noStore(200, view(result.added()));
    return switch (result.error()) {
      case NAME -> error(400, "AGENT_NAME");
      case RETURN_ADDRESS -> error(400, "AGENT_RETURN_ADDRESS");
      case TOO_MANY -> error(409, "AGENT_TOO_MANY_ADDED");
    };
  }

  /** Removes an agent added by hand and ends its connections. */
  @PostMapping(path = ApiPaths.ACCOUNT_AGENT_ADDED_REMOVE, produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<Map<String, Object>> remove(HttpServletRequest request, @PathVariable("id") String id) {
    UUID owner = RequestOwner.require(request).getId();
    if (RequestOwner.browserSession(request) == null)
      return error(403, "AGENT_BROWSER_SESSION_REQUIRED");
    return connections.remove(owner, id(id)) ? noStore(200, Map.of("removed", true)) : error(404, "AGENT_NOT_FOUND");
  }

  /** A problem stays on the page; an error the agent may hear about comes with the address to go to. */
  private static ResponseEntity<Map<String, Object>> notApprovable(AgentRequests.Checked checked) {
    return checked.problem() != null
      ? noStore(200, Map.of("status", "refused", "problem", checked.problem().name()))
      : noStore(200, SecretBody.of("status", "return", "location", checked.errorLocation()));
  }

  private static UUID id(String text) {
    try {
      UUID id = UUID.fromString(text);
      return id.toString().equalsIgnoreCase(text) ? id : NONE;
    } catch (IllegalArgumentException notAnId) {
      return NONE;
    }
  }

  private static Map<String, Object> view(AgentConnections.Summary one) {
    Map<String, Object> view = new LinkedHashMap<>();
    view.put("id", one.id().toString());
    view.put("name", one.name());
    view.put("known", one.known());
    view.put("approvedAt", one.approvedAt().toString());
    view.put("expiresAt", one.expiresAt().toString());
    view.put("waiting", one.waiting());
    view.put("lastUsedOn", text(one.lastUsedOn()));
    if (one.endedAt() != null) {
      view.put("endedAt", one.endedAt().toString());
      view.put("endReason", one.endReason());
    }
    return view;
  }

  private static Map<String, Object> view(AgentConnections.Added added) {
    Map<String, Object> view = new LinkedHashMap<>();
    view.put("id", added.id().toString());
    view.put("clientId", added.clientId());
    view.put("name", added.name());
    view.put("returnAddress", added.returnAddress());
    view.put("addedAt", added.addedAt().toString());
    return view;
  }

  private static String text(Object value) {
    return value == null ? null : value.toString();
  }

  private static ResponseEntity<Map<String, Object>> rejected(BoundedJsonBody.Rejected rejected) {
    return rejected.rejection() == BoundedJsonBody.Rejection.TOO_LARGE
      ? error(413, "AGENT_REQUEST_TOO_LARGE")
      : error(400, "AGENT_INVALID_REQUEST");
  }

  private static ResponseEntity<Map<String, Object>> error(int status, String code) {
    return noStore(status, Map.of("error", code));
  }

  private static ResponseEntity<Map<String, Object>> noStore(int status, Map<String, Object> body) {
    return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(body);
  }
}
