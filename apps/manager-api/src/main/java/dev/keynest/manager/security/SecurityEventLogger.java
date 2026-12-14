package dev.keynest.manager.security;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Fixed-field HTTP outcomes, the outcome of a scheduled keyring job, rollback anchor mismatches, re-anchors and compactions; this is not a durable
 * or actor-attributed audit log.
 */
@Component
public class SecurityEventLogger {

  private static final Logger LOG = LoggerFactory.getLogger(SecurityEventLogger.class);

  public enum Action {
    REGISTRATION_REQUEST, REGISTRATION_ACTIVATE, OWNER_VERIFICATION_REQUEST, OWNER_VERIFICATION_CONFIRM, AUTH_REGISTER, AUTH_BOOTSTRAP, AUTH_LOGIN, AUTH_LOGOUT, AUTH_LOGOUT_ALL, AUTH_PASSWORD_CHANGE, AUTH_ME, VAULT_LIST, VAULT_READ, VAULT_CREATE, VAULT_UPDATE, VAULT_DELETE, VAULT_REVEAL, VAULT_EXPORT_PREVIEW, VAULT_EXPORT_DOWNLOAD, VAULT_RESTORE_PREVIEW, VAULT_RESTORE_APPLY, VAULT_BATCH_DELETE, AI_POLICY_EXPLAIN, BROWSER_BOOTSTRAP, BROWSER_LOGIN, BROWSER_LOGOUT, BROWSER_CLEAR, BROWSER_LOGOUT_ALL, BROWSER_PASSWORD,
    /** A scheduled master key rotation (ADR-0026 §3): not an HTTP request, so its status is 0. */
    KEYRING_ROTATION_SCHEDULED,
    /** A vault row differs from its owner's rollback anchor (ADR-0025): not an HTTP request, so its status is 0. */
    VAULT_ANCHOR_MISMATCH,
    /** An operator confirmed a re-anchor or a first anchor with its one-time code (ADR-0025 §4); status 0. */
    VAULT_ANCHOR_REANCHOR,
    /** A scheduled compaction of the rollback anchor's logs (ADR-0025 §2); status 0. */
    VAULT_ANCHOR_COMPACTION
  }

  public enum Outcome {
    SUCCESS, REJECTED, ERROR, OTHER
  }

  public void record(Action action, int status) {
    Outcome outcome = status >= 500
      ? Outcome.ERROR
      : status >= 400 ? Outcome.REJECTED : status >= 200 && status < 300 ? Outcome.SUCCESS : Outcome.OTHER;
    LOG.info("security_event schema_version=1 event_id={} occurred_at={} action={} outcome={} http_status={}",
      UUID.randomUUID(), Instant.now(), action, outcome, status);
  }

  /**
   * A background job's outcome, with the same fixed fields as an HTTP event and {@code http_status=0}: there is no
   * request. Nothing about keys, users or data is logged.
   */
  public void recordJob(Action action, Outcome outcome) {
    LOG.info("security_event schema_version=1 event_id={} occurred_at={} action={} outcome={} http_status=0",
      UUID.randomUUID(), Instant.now(), action, outcome);
  }

  /**
   * ADR-0025: a vault row differs from its owner's rollback anchor. Names the item ID and the kind of mismatch (older,
   * newer, changed, unknown, missing), never content, owner or digests.
   */
  public void recordAnchorMismatch(UUID itemId, String kind) {
    LOG.warn(
      "security_event schema_version=1 event_id={} occurred_at={} action={} outcome={} http_status=0 item_id={} "
        + "mismatch={}",
      UUID.randomUUID(), Instant.now(), Action.VAULT_ANCHOR_MISMATCH, Outcome.REJECTED, itemId, kind);
  }

  /**
   * ADR-0025 §2: one scheduled compaction run, in numbers of user logs: compacted, below the size threshold, left because
   * a write kept the lock or the run was interrupted, and left because they could not be read or rewritten.
   * {@code REJECTED} when a keyring job kept running and nothing was compacted. Never IDs, paths or content.
   */
  public void recordAnchorCompaction(Outcome outcome, int compacted, int belowThreshold, int busy, int failed) {
    LOG.info(
      "security_event schema_version=1 event_id={} occurred_at={} action={} outcome={} http_status=0 compacted={} "
        + "below_threshold={} busy={} failed={}",
      UUID.randomUUID(), Instant.now(), Action.VAULT_ANCHOR_COMPACTION, outcome, compacted, belowThreshold, busy,
      failed);
  }

  /**
   * ADR-0025 §4: a confirmed start made the database as it is now the anchor of {@code users} users. Names only counts:
   * the rows per kind of difference, the users that had no log and the logs the keyring could not verify; never IDs,
   * codes, digests or content.
   */
  public void recordAnchorReanchor(int users, long items, Map<? extends Enum<?>, Long> kinds, int noLog,
    int unverifiable) {
    StringBuilder counts = new StringBuilder();
    kinds.forEach(
      (kind, count) -> counts.append(' ').append(kind.name().toLowerCase(Locale.ROOT)).append('=').append(count));
    LOG.warn(
      "security_event schema_version=1 event_id={} occurred_at={} action={} outcome={} http_status=0 users={} items={}"
        + " users_without_log={} unverifiable_logs={}{}",
      UUID.randomUUID(), Instant.now(), Action.VAULT_ANCHOR_REANCHOR, Outcome.SUCCESS, users, items, noLog,
      unverifiable, counts);
  }
}
