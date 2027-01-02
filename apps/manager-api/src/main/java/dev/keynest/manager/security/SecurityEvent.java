package dev.keynest.manager.security;

import dev.keynest.manager.security.SecurityEventLogger.Action;
import dev.keynest.manager.security.SecurityEventLogger.Outcome;
import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * ADR-0027 §7: one security event as its row stores it, with the log line's fixed fields. The extra fields are checked
 * against a fixed list here, so a row can hold only an item ID and a mismatch kind for an anchor mismatch, and only
 * the named counts for a re-anchor or a compaction. Background jobs have no HTTP status and no account.
 *
 * @param accountId the owner account central authentication resolved for this request, or {@code null}
 * @param counts    the named counts, in the log line's order: an anchor job's counts, or an AI action's provider call
 *                  ({@code provider_status} and {@code attempts}); empty for every other action
 * @param runTokenId the run token's ID (ADR-0043 §6), only for a run token event stored with its step, or {@code null}
 * @param result    a fixed AI result (ADR-0010, ADR-0039), only for the actions that ask an AI provider, or {@code null}
 * @param agentConnection the connected agent an agent event is about (ADR-0044 §7), only together with its owner
 * @param agentTool one of the three tools, only for a call of one
 * @param agentRun  the agent run's ID (ADR-0047 §8), only for an event of a run
 */
public record SecurityEvent(UUID eventId, Instant occurredAt, Action action, Outcome outcome, int httpStatus,
  UUID accountId, UUID itemId, String mismatch, Map<String, Long> counts, String result, UUID runTokenId,
  UUID agentConnection, String agentTool, UUID agentRun) {

  /** The only kinds of anchor mismatch (ADR-0025), as the log line names them. */
  static final Set<String> MISMATCHES = Set.of("older", "newer", "changed", "unknown", "missing");
  private static final List<String> COMPACTION = List.of("compacted", "below_threshold", "busy", "failed");
  private static final List<String> REANCHOR = List.of("users", "items", "users_without_log", "unverifiable_logs",
    "older", "newer", "changed", "unknown", "missing");
  /**
   * The only AI results: what a rules suggestion came to, or the fixed failure code of either AI route. Never text from
   * the owner or the provider.
   */
  public static final Set<String> AI_RESULTS = Set.of("FOUND", "NO_RULES", "UNREADABLE", "NOT_USABLE", "AI_DISABLED",
    "AI_INVALID_REQUEST", "AI_REQUEST_TOO_LARGE", "AI_PROVIDER_UNSUPPORTED", "AI_POLICY_UNSUPPORTED",
    "AI_CREDENTIAL_REQUIRED", "AI_CREDENTIAL_INVALID", "AI_RATE_LIMITED", "AI_CAPACITY_LIMITED",
    "AI_PROVIDER_AUTH_FAILED", "AI_TIMEOUT", "AI_UNAVAILABLE", "AI_INVALID_OUTPUT", "AI_SAVED_KEYS_DISABLED",
    "AI_KEY_SESSION_REQUIRED", "AI_KEY_CONFIRMATION_REQUIRED", "AI_SAVED_KEY_MISSING", "AI_SAVED_KEY_UNAVAILABLE");
  private static final Set<Action> AI = Set.of(Action.AI_RULES_SUGGEST, Action.AI_POLICY_EXPLAIN,
    Action.AI_RULES_ERROR_READ, Action.AI_BREACH_READ);
  /** An AI action's provider call (ADR-0039 §7): the provider's HTTP status, or 0 for no answer, and the attempts. */
  private static final List<String> AI_CALL = List.of("provider_status", "attempts");
  private static final Set<Action> RUN_TOKENS = Set.of(Action.RUN_TOKEN_CREATE, Action.RUN_TOKEN_REVOKE,
    Action.RUN_TOKEN_USE);
  /** ADR-0044 §7: the only agent tools, and the actions that may name a connection. */
  static final Set<String> AGENT_TOOLS = Set.of("keynest_builtin_rules", "keynest_website_rules", "keynest_status");
  /** ADR-0047 §8: the steps of one run. */
  private static final Set<Action> AGENT_RUN = Set.of(Action.AGENT_RUN_REQUEST, Action.AGENT_RUN_APPROVE,
    Action.AGENT_RUN_DECLINE, Action.AGENT_RUN_RELEASE, Action.AGENT_RUN_END);
  private static final Set<Action> AGENT = Set.of(Action.AGENT_APPROVE, Action.AGENT_CONNECT, Action.AGENT_END,
    Action.AGENT_CALL, Action.AGENT_ASK_ALLOW, Action.AGENT_RUN_REQUEST, Action.AGENT_RUN_APPROVE,
    Action.AGENT_RUN_DECLINE, Action.AGENT_RUN_RELEASE, Action.AGENT_RUN_END);
  /** What Keynest itself can end, without a request: an agent's connection, a helper's session, a run it lost sight of. */
  private static final Set<Action> OWN_ENDINGS = Set.of(Action.AGENT_END, Action.AGENT_HELPER_END,
    Action.AGENT_RUN_END);
  private static final Set<Action> JOBS = Set.of(Action.KEYRING_ROTATION_SCHEDULED, Action.VAULT_ANCHOR_MISMATCH,
    Action.VAULT_ANCHOR_REANCHOR, Action.VAULT_ANCHOR_COMPACTION);

  public SecurityEvent {
    Objects.requireNonNull(eventId, "event ID");
    Objects.requireNonNull(occurredAt, "time");
    Objects.requireNonNull(action, "action");
    Objects.requireNonNull(outcome, "outcome");
    boolean job = JOBS.contains(action);
    // No HTTP status, but an owner, and for an agent a connection.
    boolean ownEnding = OWN_ENDINGS.contains(action) && httpStatus == 0;
    if (!ownEnding && (job ? httpStatus != 0 : httpStatus < 100 || httpStatus > 599))
      throw new IllegalArgumentException("HTTP status does not fit the action");
    if (job && accountId != null)
      throw new IllegalArgumentException("background jobs have no account");
    boolean anchorMismatch = action == Action.VAULT_ANCHOR_MISMATCH;
    if (anchorMismatch != (itemId != null) || anchorMismatch != (mismatch != null))
      throw new IllegalArgumentException("only an anchor mismatch has an item ID and a kind");
    if (mismatch != null && !MISMATCHES.contains(mismatch))
      throw new IllegalArgumentException("unknown mismatch kind");
    counts = checkedCounts(action, counts == null ? Map.of() : counts);
    if (result != null && (!AI.contains(action) || !AI_RESULTS.contains(result)))
      throw new IllegalArgumentException("only an AI action has a result, from a fixed list");
    if (runTokenId != null && !RUN_TOKENS.contains(action))
      throw new IllegalArgumentException("only a run token event has a run token ID");
    if (agentConnection != null && (!AGENT.contains(action) || accountId == null)
      || action == Action.AGENT_END && ownEnding && agentConnection == null || ownEnding && accountId == null)
      throw new IllegalArgumentException("only an agent event names a connection, together with its owner");
    if (agentTool != null && (action != Action.AGENT_CALL || !AGENT_TOOLS.contains(agentTool)))
      throw new IllegalArgumentException("only an agent's call names a tool, from a fixed list");
    if (agentRun != null && (!AGENT_RUN.contains(action) || agentConnection == null))
      throw new IllegalArgumentException("only a step of an agent run names it, together with its connection");
  }

  /** An HTTP request's event, with the account that made it if it was signed in. */
  static SecurityEvent request(UUID eventId, Instant occurredAt, Action action, Outcome outcome, int httpStatus,
    UUID accountId) {
    return request(eventId, occurredAt, action, outcome, httpStatus, accountId, null);
  }

  /** An HTTP request's event with an AI result, or {@code null} for none. */
  static SecurityEvent request(UUID eventId, Instant occurredAt, Action action, Outcome outcome, int httpStatus,
    UUID accountId, String result) {
    return new SecurityEvent(eventId, occurredAt, action, outcome, httpStatus, accountId, null, null, Map.of(), result,
      null, null, null, null);
  }

  /** An agent's event (ADR-0044 §7); status 0 when Keynest itself ended the connection. */
  static SecurityEvent agent(UUID eventId, Instant occurredAt, Action action, Outcome outcome, int httpStatus,
    UUID accountId, UUID connection, String tool) {
    return new SecurityEvent(eventId, occurredAt, action, outcome, httpStatus, accountId, null, null, Map.of(), null,
      null, connection, tool, null);
  }

  /** A step of an agent run (ADR-0047 §8); status 0 when Keynest itself ended it. */
  static SecurityEvent agentRun(UUID eventId, Instant occurredAt, Action action, int httpStatus, UUID accountId,
    UUID connection, UUID run) {
    return new SecurityEvent(eventId, occurredAt, action, Outcome.SUCCESS, httpStatus, accountId, null, null, Map.of(),
      null, null, connection, null, Objects.requireNonNull(run, "run ID"));
  }

  /** A run token made, ended or used, with its ID (ADR-0043 §6). */
  static SecurityEvent runToken(UUID eventId, Instant occurredAt, Action action, UUID accountId, UUID runTokenId) {
    return new SecurityEvent(eventId, occurredAt, action, Outcome.SUCCESS, 200, accountId, null, null, Map.of(), null,
      Objects.requireNonNull(runTokenId, "run token ID"), null, null, null);
  }

  /** A background job's event: no HTTP status, no account. */
  static SecurityEvent job(UUID eventId, Instant occurredAt, Action action, Outcome outcome, UUID itemId,
    String mismatch, Map<String, Long> counts) {
    return new SecurityEvent(eventId, occurredAt, action, outcome, 0, null, itemId, mismatch, counts, null, null, null,
      null, null);
  }

  /** Whether the action asks an AI provider, so that its event may hold a fixed result and the provider call's numbers. */
  static boolean asksProvider(Action action) {
    return AI.contains(action);
  }

  private static Map<String, Long> checkedCounts(Action action, Map<String, Long> counts) {
    List<String> allowed = switch (action) {
      case VAULT_ANCHOR_COMPACTION -> COMPACTION;
      case VAULT_ANCHOR_REANCHOR -> REANCHOR;
      default -> asksProvider(action) ? AI_CALL : List.of();
    };
    if (!allowed.containsAll(counts.keySet()))
      throw new IllegalArgumentException("unknown count for " + action);
    Map<String, Long> ordered = new LinkedHashMap<>();
    for (String name : allowed) {
      Long value = counts.get(name);
      if (value == null)
        continue;
      if (value < 0)
        throw new IllegalArgumentException("a count is never negative");
      if (name.equals("provider_status") && value != 0 && (value < 100 || value > 599)
        || name.equals("attempts") && (value < 1 || value > 2))
        throw new IllegalArgumentException("an AI call count is out of its fixed range");
      ordered.put(name, value);
    }
    return Collections.unmodifiableMap(ordered);
  }

  /**
   * An AI action's provider call as counts, from the controller's request attribute, or empty when it is missing or
   * holds anything but the two names with values in their fixed ranges.
   */
  static Map<String, Long> aiCall(Map<?, ?> attribute) {
    if (attribute == null || attribute.size() != AI_CALL.size())
      return Map.of();
    Map<String, Long> call = new LinkedHashMap<>();
    for (String name : AI_CALL) {
      if (!(attribute.get(name) instanceof Long value))
        return Map.of();
      call.put(name, value);
    }
    try {
      return checkedCounts(Action.AI_RULES_SUGGEST, call);
    } catch (IllegalArgumentException outOfRange) {
      return Map.of();
    }
  }

  /** The named counts in the log line's order. The map cannot be changed. */
  @Override
  public Map<String, Long> counts() {
    return Collections.unmodifiableMap(counts);
  }

  /** The counts as the row stores them: {@code name=value} pairs separated by spaces, in a fixed order. */
  String countsText() {
    if (counts.isEmpty())
      return null;
    StringBuilder text = new StringBuilder();
    counts.forEach((name, value) -> text.append(text.isEmpty() ? "" : " ").append(name).append('=').append(value));
    return text.toString();
  }
}
