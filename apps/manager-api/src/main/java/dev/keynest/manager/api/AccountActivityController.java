package dev.keynest.manager.api;

import dev.keynest.manager.auth.RequestOwner;
import dev.keynest.manager.http.ApiPaths;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import javax.sql.DataSource;
import org.springframework.dao.DataAccessException;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * ADR-0033 §2: the signed-in owner's own recent security events (time, action, outcome), so an owner can see reveals
 * and changes they did not make. Read from the durable events (ADR-0027 §7), which hold no address, path, label or
 * secret; at most {@link #LIMIT} of the owner-facing events of the last {@link #WINDOW}, newest first, and the number of
 * successful reveals in that window. Events reach the table after a short buffer, so the newest request may be missing.
 */
@RestController
public class AccountActivityController {
  static final int LIMIT = 50;
  static final Duration WINDOW = Duration.ofDays(7);
  /**
   * Only actions an owner would act on: sign-in, sign-out, Vault changes, reveals, backups and account security. Only a
   * finished sign-in is listed: the event of a refused one, or of a password step that still needs a code, names no
   * account.
   * Routine reads (lists, identity checks, explanations) stay out, so a flood of them cannot push a reveal off the list.
   */
  static final List<String> SHOWN = List.of("AUTH_LOGIN", "AUTH_SECOND_FACTOR", "AUTH_SECOND_FACTOR_RECOVERY_CODE",
    "AUTH_LOGOUT", "AUTH_LOGOUT_ALL", "AUTH_PASSWORD_CHANGE", "BROWSER_LOGIN", "BROWSER_LOGOUT", "BROWSER_LOGOUT_ALL",
    "BROWSER_PASSWORD", "BROWSER_UNLOCK", "OWNER_VERIFICATION_REQUEST", "OWNER_VERIFICATION_CONFIRM", "VAULT_CREATE",
    "VAULT_UPDATE", "VAULT_DELETE", "VAULT_REVEAL", "VAULT_BATCH_DELETE", "VAULT_RECOVER", "VAULT_DELETE_PERMANENTLY",
    "VAULT_EXPORT_PREVIEW", "VAULT_EXPORT_DOWNLOAD", "VAULT_RESTORE_PREVIEW", "VAULT_RESTORE_APPLY",
    "VAULT_HEALTH_CHECK", "SECOND_FACTOR_SETUP", "SECOND_FACTOR_ENABLE", "SECOND_FACTOR_RECOVERY_CODES",
    "SECOND_FACTOR_DISABLE",
    // ADR-0034 §7: passkeys and the Passkey required switch, and how a sign-in or unlock was proven.
    "AUTH_SECOND_FACTOR_PASSKEY", "BROWSER_UNLOCK_PASSKEY", "BROWSER_UNLOCK_RECOVERY_CODE", "PASSKEY_ADD",
    "PASSKEY_RENAME", "PASSKEY_REMOVE", "PASSKEY_REQUIRED_ON", "PASSKEY_REQUIRED_OFF", "PASSKEY_COUNTER_REFUSED",
    // ADR-0039 §1: an impact preview counts as a reveal, so it is listed like one.
    "ACCOUNT_POLICY_PREVIEW",
    // ADR-0041 §8: saved AI provider keys. AI_KEY_USE stays out, so many uses can't push a reveal off the list.
    "AI_KEY_SAVE", "AI_KEY_REMOVE", "AI_KEY_CONFIRM", "AI_KEY_CONFIRM_PASSKEY",
    // ADR-0043 §6: run tokens made and ended. RUN_TOKEN_USE stays out, so a busy CI job can't push a reveal off the list.
    "RUN_TOKEN_CREATE", "RUN_TOKEN_REVOKE",
    // ADR-0044 §7: connected AI agents. AGENT_CALL stays out, so a busy agent can't push a reveal off the list.
    "AGENT_APPROVE", "AGENT_CONNECT", "AGENT_END",
    // ADR-0047 §8: every passkey step of agent runs, the end of a helper, and a run's secrets handed over and its end.
    // AGENT_RUN_REQUEST stays out, so a busy agent can't push anything off the list.
    "AGENT_HELPER_START", "AGENT_HELPER_END", "AGENT_TASK_ALLOW", "AGENT_ASK_ALLOW", "AGENT_RUN_APPROVE",
    "AGENT_RUN_RELEASE", "AGENT_RUN_END");
  private static final String EVENTS = "SELECT occurred_at, action, outcome FROM security_events"
    + " WHERE account_id = ? AND occurred_at > ? AND action IN ("
    + String.join(", ", Collections.nCopies(SHOWN.size(), "?")) + ") ORDER BY occurred_at DESC FETCH FIRST " + LIMIT
    + " ROWS ONLY";
  private static final String REVEALS = """
    SELECT COUNT(*) FROM security_events
    WHERE account_id = ? AND occurred_at > ? AND action = 'VAULT_REVEAL' AND outcome = 'SUCCESS'
    """;
  private static final Long ZERO = 0L;
  private final JdbcTemplate jdbc;
  private final Clock clock;

  public AccountActivityController(DataSource source, Clock clock) {
    this.jdbc = new JdbcTemplate(source);
    this.jdbc.setQueryTimeout(5);
    this.jdbc.setMaxRows(LIMIT);
    this.clock = clock;
  }

  @GetMapping(path = ApiPaths.ACCOUNT_ACTIVITY, produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<Map<String, Object>> activity(HttpServletRequest request) {
    var owner = RequestOwner.require(request).getId();
    var since = OffsetDateTime.ofInstant(clock.instant().minus(WINDOW), ZoneOffset.UTC);
    List<Map<String, Object>> events;
    Long reveals;
    try {
      var parameters = new ArrayList<Object>(List.of(owner, since));
      parameters.addAll(SHOWN);
      events = jdbc.query(EVENTS,
        (row, index) -> Map.of("occurredAt", row.getObject("occurred_at", OffsetDateTime.class).toInstant().toString(),
          "action", row.getString("action"), "outcome", row.getString("outcome")),
        parameters.toArray());
      reveals = jdbc.queryForObject(REVEALS, Long.class, owner, since);
    } catch (DataAccessException unavailable) {
      // No SQL, row or account detail leaves this boundary.
      return ResponseEntity.status(503).cacheControl(CacheControl.noStore())
        .body(Map.of("error", "activity_unavailable"));
    }
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(
      Map.of("events", events, "windowDays", WINDOW.toDays(), "reveals", Objects.requireNonNullElse(reveals, ZERO)));
  }
}
