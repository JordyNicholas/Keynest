package dev.keynest.manager.api;

import dev.keynest.manager.helper.HelperTasks;
import dev.keynest.manager.helper.Helpers;
import dev.keynest.manager.helper.TaskEntry;
import dev.keynest.manager.http.ApiPaths;
import dev.keynest.manager.http.BoundedJsonBody;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The helper's own side of agent runs (ADR-0047 §6): using its start code, reporting its tasks, and closing. {@link
 * HelperGateFilter} ran before. No answer holds anything from the Vault, and nothing here releases a login.
 */
@RestController
public class HelperController {
  private static final int CODE_MAX = 128;
  private final Helpers helpers;
  private final HelperTasks tasks;

  public HelperController(Helpers helpers, HelperTasks tasks) {
    this.helpers = helpers;
    this.tasks = tasks;
  }

  /** Every code that doesn't work gets the same answer, whatever the reason. */
  @PostMapping(path = ApiPaths.HELPER_SESSION, produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<Map<String, Object>> session(HttpServletRequest request) {
    String code;
    try {
      code = BoundedJsonBody.read(request, HelperGateFilter.MAX_CODE_BYTES, Map.of("code", CODE_MAX)).get("code");
    } catch (BoundedJsonBody.Rejected rejected) {
      return rejected.rejection() == BoundedJsonBody.Rejection.TOO_LARGE
        ? error(413, "request_too_large")
        : error(400, "HELPER_INVALID_REQUEST");
    }
    Optional<Helpers.Started> started;
    try {
      started = helpers.exchange(code);
    } catch (RuntimeException unavailable) {
      // No SQL, key or owner detail leaves this boundary.
      return error(503, "HELPER_FAILED");
    }
    if (started.isEmpty())
      return error(401, "HELPER_CODE_REFUSED");
    // The session is committed with its own event.
    request.setAttribute(SecurityEventFilter.STORED, Boolean.TRUE);
    var made = started.orElseThrow();
    return noStore(200, new RedactedBody().with("session", made.session()).with("name", made.name()).with("expiresAt",
      made.expiresAt().toString()));
  }

  /** Takes the whole list of tasks and answers with the state of each: NEW, ALLOWED or CHANGED. */
  @PostMapping(path = ApiPaths.HELPER_TASKS, produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<Map<String, Object>> tasks(HttpServletRequest request) {
    byte[] session = HelperGateFilter.presented(request).orElseThrow();
    List<TaskEntry> entries;
    byte[] body = null;
    try {
      if (request.getContentType() == null
        || !MediaType.APPLICATION_JSON.equalsTypeAndSubtype(MediaType.parseMediaType(request.getContentType())))
        return error(400, "HELPER_INVALID_REQUEST");
      body = request.getInputStream().readNBytes(HelperGateFilter.MAX_TASKS_BYTES + 1);
      if (body.length > HelperGateFilter.MAX_TASKS_BYTES)
        return error(413, "request_too_large");
      entries = TaskEntry.readAll(body);
    } catch (IOException | RuntimeException refused) {
      return error(400, "HELPER_TASKS_REFUSED");
    } finally {
      if (body != null)
        Arrays.fill(body, (byte) 0);
    }
    Optional<Map<String, String>> states;
    try {
      states = helpers.during(session, helper -> tasks.report(helper, entries));
    } catch (RuntimeException unavailable) {
      return error(503, "HELPER_FAILED");
    }
    return states.map(known -> noStore(200, new RedactedBody().with("tasks", known)))
      .orElseGet(() -> error(401, "authentication_required"));
  }

  @PostMapping(path = ApiPaths.HELPER_END, produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<Map<String, Object>> end(HttpServletRequest request) {
    byte[] session = HelperGateFilter.presented(request).orElseThrow();
    try {
      return helpers.end(session) ? noStore(200, Map.of("ended", true)) : error(401, "authentication_required");
    } catch (RuntimeException unavailable) {
      return error(503, "HELPER_FAILED");
    }
  }

  private static ResponseEntity<Map<String, Object>> error(int status, String code) {
    return noStore(status, Map.of("error", code));
  }

  private static ResponseEntity<Map<String, Object>> noStore(int status, Map<String, Object> body) {
    return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(body);
  }
}
