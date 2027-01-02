package dev.keynest.manager.security;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Fixed-field HTTP outcomes, the outcome of a scheduled keyring job, rollback anchor mismatches, re-anchors and
 * compactions. Each event is a log line and, through {@link SecurityEventStore}, a row with the same event ID and time
 * (ADR-0027 §7). The log line is always written and stays the complete copy; the row may be dropped. This is not
 * tamper-evident audit.
 */
@Component
public class SecurityEventLogger {

  private static final Logger LOG = LoggerFactory.getLogger(SecurityEventLogger.class);
  private final SecurityEventStore store;

  /** Log lines only, with no rows: for tests that do not need the database. */
  public SecurityEventLogger() {
    this(null);
  }

  @Autowired
  public SecurityEventLogger(SecurityEventStore store) {
    this.store = store;
  }

  public enum Action {
    REGISTRATION_REQUEST, REGISTRATION_ACTIVATE, OWNER_VERIFICATION_REQUEST, OWNER_VERIFICATION_CONFIRM, AUTH_REGISTER, AUTH_BOOTSTRAP, AUTH_LOGIN, AUTH_LOGOUT, AUTH_LOGOUT_ALL, AUTH_PASSWORD_CHANGE, AUTH_ME, VAULT_LIST, VAULT_READ, VAULT_CREATE, VAULT_UPDATE, VAULT_DELETE, VAULT_REVEAL, VAULT_EXPORT_PREVIEW, VAULT_EXPORT_DOWNLOAD, VAULT_RESTORE_PREVIEW, VAULT_RESTORE_APPLY, VAULT_BATCH_DELETE, VAULT_RECENTLY_DELETED_LIST, VAULT_RECOVER, VAULT_DELETE_PERMANENTLY, VAULT_HEALTH_CHECK, VAULT_BREACH_CHECK, AI_POLICY_EXPLAIN, AI_RULES_SUGGEST, AI_RULES_ERROR_READ, AI_BREACH_READ, ACCOUNT_POLICY_PREVIEW, BROWSER_BOOTSTRAP, BROWSER_LOGIN, BROWSER_LOGOUT, BROWSER_CLEAR, BROWSER_LOGOUT_ALL, BROWSER_PASSWORD, BROWSER_UNLOCK,
    /** ADR-0029: the owner's authenticator-app second factor; outcome only, never a code or secret. */
    SECOND_FACTOR_SETUP, SECOND_FACTOR_ENABLE, SECOND_FACTOR_RECOVERY_CODES, SECOND_FACTOR_DISABLE,
    /** ADR-0029: the code step of a bearer sign-in, and the same step finished with a recovery code. */
    AUTH_SECOND_FACTOR, AUTH_SECOND_FACTOR_RECOVERY_CODE,
    /** ADR-0034 §7: the code step finished with a passkey, and the reveal unlock by each way in. */
    AUTH_SECOND_FACTOR_PASSKEY, BROWSER_UNLOCK_PASSKEY, BROWSER_UNLOCK_RECOVERY_CODE,
    /** ADR-0034 §7: passkeys and the Passkey required switch; never a key, credential ID or challenge. */
    PASSKEY_CHECK, PASSKEY_OPTIONS, PASSKEY_ADD, PASSKEY_RENAME, PASSKEY_REMOVE, PASSKEY_REQUIRED, PASSKEY_REQUIRED_ON, PASSKEY_REQUIRED_OFF,
    /** ADR-0034 §4: a passkey's signature counter did not move forward (a cloned security key); status 401. */
    PASSKEY_COUNTER_REFUSED,
    /** ADR-0041 §8: an owner's saved AI provider key; never the provider, the key or the text. */
    AI_KEY_SAVE, AI_KEY_REMOVE, AI_KEY_CONFIRM, AI_KEY_CONFIRM_PASSKEY, AI_KEY_USE,
    /** ADR-0043 §6: an owner's run token; never the token, its name, a variable, an item or a secret. */
    RUN_TOKEN_CREATE, RUN_TOKEN_REVOKE, RUN_TOKEN_USE,
    /** ADR-0044 §7: an AI agent approved, connected, ended and calling; never its input, answer, code or token. */
    AGENT_APPROVE, AGENT_CONNECT, AGENT_END, AGENT_CALL,
    /**
     * ADR-0047 §8: an agent run's helper started and ended, a task allowed, and an agent allowed to ask; never a helper's
     * or a task's name, a command, a file, a login, a code or a token.
     */
    AGENT_HELPER_START, AGENT_HELPER_END, AGENT_TASK_ALLOW, AGENT_ASK_ALLOW,
    /**
     * ADR-0047 §8: one run was asked for, approved, declined, handed its secrets, and over; with its ID, and never the
     * task, its command, a file, a login or the exit code.
     */
    AGENT_RUN_REQUEST, AGENT_RUN_APPROVE, AGENT_RUN_DECLINE, AGENT_RUN_RELEASE, AGENT_RUN_END,
    /** A scheduled master key rotation (ADR-0026 §3): not an HTTP request, so its status is 0. */
    KEYRING_ROTATION_SCHEDULED,
    /** A vault row differs from its owner's rollback anchor (ADR-0025): not an HTTP request, so its status is 0. */
    VAULT_ANCHOR_MISMATCH,
    /** An operator confirmed a re-anchor or a first anchor with its one-time code (ADR-0025 §4); status 0. */
    VAULT_ANCHOR_REANCHOR,
    /** A scheduled compaction of the rollback anchor's logs (ADR-0025 §2); status 0. */
    VAULT_ANCHOR_COMPACTION
  }

  /** Request attribute with the account ID (a UUID) of a signed-in request or of a sign-in that issued its session. */
  public static final String ACTOR = SecurityEventLogger.class.getName() + ".actor";
  /**
   * The request attribute an AI controller sets to its fixed result (ADR-0010, ADR-0039), which the HTTP event then
   * carries. Only values in {@link SecurityEvent#AI_RESULTS} are kept.
   */
  public static final String AI_RESULT = SecurityEventLogger.class.getName() + ".aiResult";
  /**
   * The request attribute an AI controller sets to its provider call's fixed numbers (ADR-0039 §7), a map of
   * {@code provider_status} and {@code attempts}, which the HTTP event then carries as counts. Anything else is dropped.
   */
  public static final String AI_CALL = SecurityEventLogger.class.getName() + ".aiCall";

  public enum Outcome {
    SUCCESS, REJECTED, ERROR, OTHER
  }

  public void record(Action action, int status) {
    record(action, status, null);
  }

  /**
   * An HTTP request's outcome. {@code accountId} is the owner central authentication resolved for a signed-in request,
   * or {@code null}; it goes to the row only, never to the log line, which keeps its fixed fields.
   */
  public void record(Action action, int status, UUID accountId) {
    record(action, status, accountId, null);
  }

  /** The same, with an AI action's fixed result, or {@code null}; any other value is dropped, never logged. */
  public void record(Action action, int status, UUID accountId, String aiResult) {
    record(action, status, accountId, aiResult, null);
  }

  /**
   * The same, with an AI action's provider call ({@code provider_status} and {@code attempts}), or {@code null}. Values
   * outside their fixed ranges are dropped, never logged.
   */
  public void record(Action action, int status, UUID accountId, String aiResult, Map<?, ?> aiCall) {
    boolean ai = SecurityEvent.asksProvider(action);
    String result = ai && aiResult != null && SecurityEvent.AI_RESULTS.contains(aiResult) ? aiResult : null;
    Map<String, Long> call = ai ? SecurityEvent.aiCall(aiCall) : Map.of();
    Outcome outcome = outcome(status);
    UUID eventId = UUID.randomUUID();
    Instant occurredAt = now();
    if (result == null && call.isEmpty())
      LOG.info("security_event schema_version=1 event_id={} occurred_at={} action={} outcome={} http_status={}",
        eventId, occurredAt, action, outcome, status);
    else {
      StringBuilder extra = new StringBuilder();
      if (result != null)
        extra.append(" result=").append(result);
      call.forEach((name, value) -> extra.append(' ').append(name).append('=').append(value));
      LOG.info("security_event schema_version=1 event_id={} occurred_at={} action={} outcome={} http_status={}{}",
        eventId, occurredAt, action, outcome, status, extra);
    }
    store(() -> new SecurityEvent(eventId, occurredAt, action, outcome, status, accountId, null, null, call, result,
      null, null, null, null));
  }

  /**
   * ADR-0043 §6: a run token was made, ended by its owner, or used. Unlike other events the row is written now, in the
   * caller's transaction, and a failure reaches the caller, so the step doesn't happen without its record. The log line,
   * with the same event ID, follows the commit.
   */
  public void recordRunToken(Action action, UUID accountId, UUID runTokenId) {
    if (!TransactionSynchronizationManager.isActualTransactionActive())
      throw new IllegalStateException("a run token event needs the transaction of its step");
    SecurityEvent event = SecurityEvent.runToken(UUID.randomUUID(), now(), action, accountId, runTokenId);
    storeWithStep(event, " run_token_id=" + runTokenId);
  }

  /**
   * ADR-0047 §8: a step of an agent run's setup, written like a run token's, so the step doesn't happen without its record.
   * {@code status} is 0 when Keynest itself ended a helper's session. The connection goes to the row only.
   */
  public void recordAgentRunStep(Action action, int status, UUID accountId, UUID connection) {
    if (!TransactionSynchronizationManager.isActualTransactionActive())
      throw new IllegalStateException("an agent run event needs the transaction of its step");
    storeWithStep(
      SecurityEvent.agent(UUID.randomUUID(), now(), action, Outcome.SUCCESS, status, accountId, connection, null), "");
  }

  /** As {@link #recordAgentRunStep}, for a step of one run, whose ID goes to the row and the log line. */
  public void recordAgentRun(Action action, int status, UUID accountId, UUID connection, UUID run) {
    if (!TransactionSynchronizationManager.isActualTransactionActive())
      throw new IllegalStateException("an agent run event needs the transaction of its step");
    storeWithStep(SecurityEvent.agentRun(UUID.randomUUID(), now(), action, status, accountId, connection, run),
      " agent_run_id=" + run);
  }

  private void storeWithStep(SecurityEvent event, String extra) {
    if (store != null)
      store.writeNow(event);
    TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
      @Override
      public void afterCompletion(int status) {
        if (status == STATUS_COMMITTED)
          LOG.info("security_event schema_version=1 event_id={} occurred_at={} action={} outcome={} http_status={}{}",
            event.eventId(), event.occurredAt(), event.action(), event.outcome(), event.httpStatus(), extra);
      }
    });
  }

  /**
   * An agent route's outcome (ADR-0044 §7). The owner, the connection and the tool go to the row; the log line names
   * only the tool.
   */
  public void recordAgent(Action action, int status, UUID accountId, UUID connection, String tool) {
    UUID eventId = UUID.randomUUID();
    Instant occurredAt = now();
    Outcome outcome = outcome(status);
    if (tool == null)
      LOG.info("security_event schema_version=1 event_id={} occurred_at={} action={} outcome={} http_status={}",
        eventId, occurredAt, action, outcome, status);
    else
      LOG.info("security_event schema_version=1 event_id={} occurred_at={} action={} outcome={} http_status={} tool={}",
        eventId, occurredAt, action, outcome, status, SecurityEvent.AGENT_TOOLS.contains(tool) ? tool : "unknown");
    store(() -> SecurityEvent.agent(eventId, occurredAt, action, outcome, status, accountId, connection, tool));
  }

  /** A call refused before any connection was known: a log line and no row, so strangers can't fill the table. */
  public void logAgentCall(int status) {
    LOG.info("security_event schema_version=1 event_id={} occurred_at={} action={} outcome={} http_status={}",
      UUID.randomUUID(), now(), Action.AGENT_CALL, outcome(status), status);
  }

  /** A connection that Keynest itself ended (ADR-0044 §4): no HTTP request, so its status is 0. */
  public void recordAgentEnd(UUID accountId, UUID connection) {
    UUID eventId = UUID.randomUUID();
    Instant occurredAt = now();
    LOG.info("security_event schema_version=1 event_id={} occurred_at={} action={} outcome={} http_status=0", eventId,
      occurredAt, Action.AGENT_END, Outcome.SUCCESS);
    store(() -> SecurityEvent.agent(eventId, occurredAt, Action.AGENT_END, Outcome.SUCCESS, 0, accountId, connection,
      null));
  }

  private static Outcome outcome(int status) {
    return status >= 500
      ? Outcome.ERROR
      : status >= 400 ? Outcome.REJECTED : status >= 200 && status < 300 ? Outcome.SUCCESS : Outcome.OTHER;
  }

  /**
   * A background job's outcome, with the same fixed fields as an HTTP event and {@code http_status=0}: there is no
   * request. Nothing about keys, users or data is logged.
   */
  public void recordJob(Action action, Outcome outcome) {
    UUID eventId = UUID.randomUUID();
    Instant occurredAt = now();
    LOG.info("security_event schema_version=1 event_id={} occurred_at={} action={} outcome={} http_status=0", eventId,
      occurredAt, action, outcome);
    store(() -> SecurityEvent.job(eventId, occurredAt, action, outcome, null, null, Map.of()));
  }

  /**
   * ADR-0025: a vault row differs from its owner's rollback anchor. Names the item ID and the kind of mismatch (older,
   * newer, changed, unknown, missing), never content, owner or digests.
   */
  public void recordAnchorMismatch(UUID itemId, String kind) {
    UUID eventId = UUID.randomUUID();
    Instant occurredAt = now();
    LOG.warn("security_event schema_version=1 event_id={} occurred_at={} action={} outcome={} http_status=0 item_id={} "
      + "mismatch={}", eventId, occurredAt, Action.VAULT_ANCHOR_MISMATCH, Outcome.REJECTED, itemId, kind);
    store(() -> SecurityEvent.job(eventId, occurredAt, Action.VAULT_ANCHOR_MISMATCH, Outcome.REJECTED, itemId, kind,
      Map.of()));
  }

  /**
   * ADR-0025 §2: one scheduled compaction run, in numbers of user logs: compacted, below the size threshold, left because
   * a write kept the lock or the run was interrupted, and left because they could not be read or rewritten.
   * {@code REJECTED} when a keyring job kept running and nothing was compacted. Never IDs, paths or content.
   */
  public void recordAnchorCompaction(Outcome outcome, int compacted, int belowThreshold, int busy, int failed) {
    UUID eventId = UUID.randomUUID();
    Instant occurredAt = now();
    LOG.info(
      "security_event schema_version=1 event_id={} occurred_at={} action={} outcome={} http_status=0 compacted={} "
        + "below_threshold={} busy={} failed={}",
      eventId, occurredAt, Action.VAULT_ANCHOR_COMPACTION, outcome, compacted, belowThreshold, busy, failed);
    Map<String, Long> counts = new LinkedHashMap<>();
    counts.put("compacted", (long) compacted);
    counts.put("below_threshold", (long) belowThreshold);
    counts.put("busy", (long) busy);
    counts.put("failed", (long) failed);
    store(() -> SecurityEvent.job(eventId, occurredAt, Action.VAULT_ANCHOR_COMPACTION, outcome, null, null, counts));
  }

  /**
   * ADR-0025 §4: a confirmed start made the database as it is now the anchor of {@code users} users. Names only counts:
   * the rows per kind of difference, the users that had no log and the logs the keyring could not verify; never IDs,
   * codes, digests or content.
   */
  public void recordAnchorReanchor(int users, long items, Map<? extends Enum<?>, Long> kinds, int noLog,
    int unverifiable) {
    StringBuilder text = new StringBuilder();
    Map<String, Long> counts = new LinkedHashMap<>();
    counts.put("users", (long) users);
    counts.put("items", items);
    counts.put("users_without_log", (long) noLog);
    counts.put("unverifiable_logs", (long) unverifiable);
    kinds.forEach((kind, count) -> {
      String name = kind.name().toLowerCase(Locale.ROOT);
      text.append(' ').append(name).append('=').append(count);
      counts.put(name, count);
    });
    UUID eventId = UUID.randomUUID();
    Instant occurredAt = now();
    LOG.warn(
      "security_event schema_version=1 event_id={} occurred_at={} action={} outcome={} http_status=0 users={} items={}"
        + " users_without_log={} unverifiable_logs={}{}",
      eventId, occurredAt, Action.VAULT_ANCHOR_REANCHOR, Outcome.SUCCESS, users, items, noLog, unverifiable, text);
    store(
      () -> SecurityEvent.job(eventId, occurredAt, Action.VAULT_ANCHOR_REANCHOR, Outcome.SUCCESS, null, null, counts));
  }

  /** The event time, to the microsecond, so the log line and the database row show the same instant. */
  private static Instant now() {
    return Instant.now().truncatedTo(ChronoUnit.MICROS);
  }

  /**
   * Queues the row after its log line is written. A row that fails the fixed-field checks is dropped and counted like
   * one the queue had no room for; the log line already holds the event, and the caller is never interrupted.
   */
  private void store(Supplier<SecurityEvent> event) {
    if (store == null)
      return;
    SecurityEvent row;
    try {
      row = event.get();
    } catch (RuntimeException invalid) {
      store.dropInvalid();
      return;
    }
    store.offer(row);
  }
}
