package dev.keynest.manager.agent;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;

/**
 * Checks what an agent asks for on the approval page (ADR-0044 §3). The page passes on the query it was opened with, and
 * every decision is made here, twice: before the page shows anything and again when the owner approves. Until the agent
 * and its return address are both known to be right, a problem stays on the page and names no address to go to.
 */
@Service
public class AgentRequests {
  /** Longest query the page may pass on. */
  public static final int MAX_QUERY = 4096;
  static final int MAX_STATE = 1024;
  private static final Pattern CHALLENGE = Pattern.compile("[A-Za-z0-9_-]{43}");

  /** Why a request stays on the page. */
  public enum Problem {
    UNREADABLE, UNKNOWN_AGENT, RETURN_ADDRESS
  }

  /** Exactly one part is set. */
  public record Checked(Problem problem, String errorLocation, Request request) {
  }

  /** A request that may be approved. */
  public record Request(String clientId, UUID addedClient, String agentName, ReturnAddress matched,
    String returnAddress, String challenge, String state) {
    public String returnHost() {
      return matched.host();
    }

    public boolean onThisComputer() {
      return matched.local();
    }

    /** Never the state or the challenge. */
    @Override
    public String toString() {
      return "AgentRequest[" + agentName + "]";
    }
  }

  private final AgentAddresses addresses;
  private final AgentConnectionStore store;

  AgentRequests(AgentAddresses addresses, AgentConnectionStore store) {
    this.addresses = addresses;
    this.store = store;
  }

  public Checked check(UUID owner, String query) {
    Optional<FormFields> parsed = query == null || query.length() > MAX_QUERY
      ? Optional.empty()
      : FormFields.parse(query);
    if (parsed.isEmpty())
      return new Checked(Problem.UNREADABLE, null, null);
    FormFields fields = parsed.orElseThrow();
    if (fields.repeats("client_id") || fields.repeats("redirect_uri"))
      return new Checked(Problem.UNREADABLE, null, null);
    Agent agent = agent(owner, fields.get("client_id")).orElse(null);
    if (agent == null)
      return new Checked(Problem.UNKNOWN_AGENT, null, null);
    String returnAddress = fields.get("redirect_uri");
    ReturnAddress matched = returnAddress == null
      ? null
      : agent.returnAddresses().stream().filter(listed -> listed.accepts(returnAddress)).findFirst().orElse(null);
    if (matched == null)
      return new Checked(Problem.RETURN_ADDRESS, null, null);
    // From here on the agent is told, at its own address.
    ReturnAddress target = ReturnAddress.parse(returnAddress).orElseThrow();
    String state = fields.repeats("state") ? null : fields.get("state");
    if (state != null && state.length() > MAX_STATE)
      return refused(target, null, "invalid_request");
    String error = error(fields);
    if (error != null)
      return refused(target, state, error);
    return new Checked(null, null, new Request(agent.clientId(), agent.addedClient(), agent.name(), target,
      returnAddress, fields.get("code_challenge"), state));
  }

  /** Where Cancel sends the browser. */
  public String cancelLocation(Request request) {
    return location(request.matched(), request.state(), "error", "access_denied");
  }

  String approvedLocation(Request request, String code) {
    return location(request.matched(), request.state(), "code", code);
  }

  private String error(FormFields fields) {
    String responseType = fields.get("response_type");
    if (fields.anyRepeated() || responseType == null)
      return "invalid_request";
    if (!responseType.equals("code"))
      return "unsupported_response_type";
    String challenge = fields.get("code_challenge");
    if (challenge == null || !CHALLENGE.matcher(challenge).matches()
      || !"S256".equals(fields.get("code_challenge_method")))
      return "invalid_request";
    String scope = fields.get("scope");
    if (scope != null && !scope.equals(AgentAddresses.SCOPE))
      return "invalid_scope";
    return addresses.resource().equals(fields.get("resource")) ? null : "invalid_target";
  }

  private Checked refused(ReturnAddress target, String state, String error) {
    return new Checked(null, location(target, state, "error", error), null);
  }

  private String location(ReturnAddress target, String state, String name, String value) {
    StringBuilder query = new StringBuilder(name).append('=').append(encode(value));
    if (state != null)
      query.append("&state=").append(encode(state));
    return target.with(query.append("&iss=").append(encode(addresses.issuer())).toString());
  }

  private static String encode(String value) {
    return URLEncoder.encode(value, StandardCharsets.UTF_8);
  }

  // ---- which agents --------------------------------------------------------------------------------------------------

  record Agent(String clientId, UUID addedClient, String name, List<ReturnAddress> returnAddresses) {
  }

  /** The ID Keynest gives an agent added by hand. */
  static String addedClientId(UUID id) {
    return "keynest-agent-" + id;
  }

  private Optional<Agent> agent(UUID owner, String clientId) {
    if (clientId == null)
      return Optional.empty();
    var known = KnownAgents.find(clientId);
    if (known.isPresent())
      return known.map(agent -> new Agent(agent.clientId(), null, agent.name(), agent.returnAddresses()));
    if (!clientId.matches("keynest-agent-[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}"))
      return Optional.empty();
    return store.client(owner, UUID.fromString(clientId.substring("keynest-agent-".length())))
      .map(added -> new Agent(clientId, added.id(), added.name(),
        List.of(ReturnAddress.parse(added.returnAddress()).orElseThrow())));
  }
}
