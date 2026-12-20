package dev.keynest.manager.api;

import dev.keynest.manager.auth.RequestOwner;
import dev.keynest.manager.http.ApiPaths;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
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
 * secret; at most {@link #LIMIT} events of the last {@link #WINDOW}, newest first. Events reach the table after a short
 * buffer, so the newest request may be missing.
 */
@RestController
public class AccountActivityController {
  static final int LIMIT = 50;
  static final Duration WINDOW = Duration.ofDays(7);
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
    var owner = RequestOwner.require(request);
    List<Map<String, Object>> events;
    try {
      events = read(owner.getId());
    } catch (DataAccessException unavailable) {
      // No SQL, row or account detail leaves this boundary.
      return ResponseEntity.status(503).cacheControl(CacheControl.noStore())
        .body(Map.of("error", "activity_unavailable"));
    }
    return ResponseEntity.ok().cacheControl(CacheControl.noStore())
      .body(Map.of("events", events, "windowDays", WINDOW.toDays()));
  }

  private List<Map<String, Object>> read(UUID owner) {
    var since = OffsetDateTime.ofInstant(clock.instant().minus(WINDOW), ZoneOffset.UTC);
    return jdbc.query("""
      SELECT occurred_at, action, outcome FROM security_events WHERE account_id = ? AND occurred_at > ?
      ORDER BY occurred_at DESC FETCH FIRST 50 ROWS ONLY
      """,
      (row, index) -> Map.of("occurredAt", row.getObject("occurred_at", OffsetDateTime.class).toInstant().toString(),
        "action", row.getString("action"), "outcome", row.getString("outcome")),
      owner, since);
  }
}
