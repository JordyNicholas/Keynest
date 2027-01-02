package dev.keynest.manager.api;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.keynest.manager.agentrun.AgentRuns;
import dev.keynest.manager.helper.FoundFiles;
import dev.keynest.manager.helper.HelperTasks;
import dev.keynest.manager.helper.Helpers;
import dev.keynest.manager.helper.Runs;
import dev.keynest.manager.helper.TaskEntry;
import dev.keynest.manager.http.ApiPaths;
import dev.keynest.manager.http.BoundedJsonBody;
import dev.keynest.manager.http.SecretBody;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Supplier;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The helper's own side of agent runs (ADR-0047 §6): using its start code, reporting its tasks, taking a run the
 * owner approved, and closing. {@link HelperGateFilter} ran before. Only {@link #pickUp} answers with anything from the
 * Vault.
 */
@RestController
public class HelperController {
  private static final int CODE_MAX = 128;
  private final Helpers helpers;
  private final HelperTasks tasks;
  private final AgentRuns runs;

  public HelperController(Helpers helpers, HelperTasks tasks, AgentRuns runs) {
    this.helpers = helpers;
    this.tasks = tasks;
    this.runs = runs;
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
    return with(request, "HELPER_TASKS_REFUSED", TaskEntry::readAll,
      (session, entries) -> helpers.during(session, helper -> tasks.report(helper, entries))
        .map(known -> noStore(200, new RedactedBody().with("tasks", known))));
  }

  /** What waits for this helper: runs whose files it should report, and an approved one to pick up. Asked often. */
  @PostMapping(path = ApiPaths.HELPER_WORK, produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<Map<String, Object>> work(HttpServletRequest request) {
    byte[] session = HelperGateFilter.presented(request).orElseThrow();
    return answered(() -> runs.work(session).map(
      work -> noStore(200, new RedactedBody().with("check", named(work.check())).with("ready", named(work.ready())))));
  }

  /** The task's entry and the files' fingerprints as the helper finds them, for a run that was asked for. */
  @PostMapping(path = ApiPaths.HELPER_RUN_FILES, produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<Map<String, Object>> files(HttpServletRequest request, @PathVariable("id") String id) {
    return with(request, "HELPER_INVALID_REQUEST", FoundFiles::read,
      (session, found) -> runs.checked(session, run(id), found)
        .map(step -> step == Runs.Step.DONE ? noStore(200, Map.of("state", "WAITING")) : notDone(step)));
  }

  /**
   * Hands an approved run its secrets, once, when the helper finds exactly what the owner approved. The one answer of
   * Keynest's helper routes that holds something from the Vault.
   */
  @PostMapping(path = ApiPaths.HELPER_RUN_PICK_UP, produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<Map<String, Object>> pickUp(HttpServletRequest request, @PathVariable("id") String id) {
    return with(request, "HELPER_INVALID_REQUEST", FoundFiles::read,
      (session, found) -> runs.release(session, run(id), found).map(release -> {
        if (release.step() != Runs.Step.DONE)
          return notDone(release.step());
        // The run is handed over with its own event.
        request.setAttribute(SecurityEventFilter.STORED, Boolean.TRUE);
        var secrets = new RedactedBody();
        release.secrets().forEach(secrets::with);
        return noStore(200, SecretBody.of("run", run(id).toString(), "secrets", secrets));
      }));
  }

  /** How the command ended: {@code {"started":true,"exitCode":0}}, or {@code {"started":false}}. */
  @PostMapping(path = ApiPaths.HELPER_RUN_END, produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<Map<String, Object>> ended(HttpServletRequest request, @PathVariable("id") String id) {
    return with(request, "HELPER_INVALID_REQUEST", RunEnd::read,
      (session, end) -> runs.finished(session, run(id), end.started(), end.exitCode()).map(
        state -> state.map(now -> noStore(200, Map.of("state", now))).orElseGet(() -> notDone(Runs.Step.NOT_NOW))));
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

  // ---- shared --------------------------------------------------------------------------------------------------------

  /** {@code exitCode} is {@code null} when a system gave none, or one that no exit code is. */
  private record RunEnd(boolean started, Integer exitCode) {
    private static final ObjectMapper JSON = new ObjectMapper(JsonFactory.builder()
      .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(1).maxNumberLength(20).build()).build())
      .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION).enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private static RunEnd read(byte[] body) {
      try {
        JsonNode root = JSON.readTree(body);
        JsonNode started = root.get("started");
        JsonNode code = root.get("exitCode");
        if (!root.isObject() || started == null || !started.isBoolean() || root.size() > (code == null ? 1 : 2)
          || code != null && (!started.booleanValue() || !code.isNull() && !code.isIntegralNumber()))
          throw new IllegalArgumentException("run end not valid");
        return new RunEnd(started.booleanValue(), code != null && code.isInt() ? code.intValue() : null);
      } catch (IOException unreadable) {
        throw new IllegalArgumentException("run end not valid");
      }
    }
  }

  /** Reads the body with {@code read}, which throws for anything that isn't allowed, and answers as {@link #answered}. */
  private static <T> ResponseEntity<Map<String, Object>> with(HttpServletRequest request, String refused,
    Function<byte[], T> read, BiFunction<byte[], T, Optional<ResponseEntity<Map<String, Object>>>> use) {
    byte[] session = HelperGateFilter.presented(request).orElseThrow();
    T content;
    byte[] body = null;
    try {
      if (request.getContentType() == null
        || !MediaType.APPLICATION_JSON.equalsTypeAndSubtype(MediaType.parseMediaType(request.getContentType())))
        return error(400, "HELPER_INVALID_REQUEST");
      body = request.getInputStream().readNBytes(HelperGateFilter.MAX_TASKS_BYTES + 1);
      if (body.length > HelperGateFilter.MAX_TASKS_BYTES)
        return error(413, "request_too_large");
      content = read.apply(body);
    } catch (IOException | RuntimeException unreadable) {
      return error(400, refused);
    } finally {
      if (body != null)
        Arrays.fill(body, (byte) 0);
    }
    return answered(() -> use.apply(session, content));
  }

  /** Empty is a session that doesn't work. */
  private static ResponseEntity<Map<String, Object>> answered(
    Supplier<Optional<ResponseEntity<Map<String, Object>>>> step) {
    try {
      return step.get().orElseGet(() -> error(401, "authentication_required"));
    } catch (RuntimeException unavailable) {
      // No SQL, key or owner detail leaves this boundary.
      return error(503, "HELPER_FAILED");
    }
  }

  /** An ID that isn't one names no run, like every other that this helper doesn't have. */
  private static UUID run(String id) {
    UUID run = AgentRunRequest.parse(id);
    return run == null ? new UUID(0, 0) : run;
  }

  private static ResponseEntity<Map<String, Object>> notDone(Runs.Step step) {
    return error(409, step == Runs.Step.WITHDRAWN ? "HELPER_RUN_WITHDRAWN" : "HELPER_RUN_NOT_READY");
  }

  private static List<Map<String, Object>> named(Map<UUID, String> runs) {
    List<Map<String, Object>> named = new ArrayList<>();
    runs.forEach((run, task) -> named.add(new RedactedBody().with("run", run.toString()).with("task", task)));
    return named;
  }

  private static ResponseEntity<Map<String, Object>> error(int status, String code) {
    return noStore(status, Map.of("error", code));
  }

  private static ResponseEntity<Map<String, Object>> noStore(int status, Map<String, Object> body) {
    return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(body);
  }
}
