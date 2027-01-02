package dev.keynest.cli;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The routes of a helper (ADR-0047 §6). The server is asked what it waits for and never believed on what to run: of its
 * answers the helper uses task names it already knows, run IDs and the secrets.
 */
final class HelperServer {
  private static final String HELPER = "/api/v1/helper/";
  private static final Pattern CODE = Pattern.compile("keynest_start_[A-Za-z0-9_-]{43}");
  private static final Pattern SESSION = Pattern.compile("keynest_helper_[A-Za-z0-9_-]{43}");
  private static final Pattern RUN = Pattern.compile("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}");

  /** The session ended, whatever ended it. */
  static final class Over extends Exception {
    private static final long serialVersionUID = 1L;

    private Over() {
      super("the session is over", null, false, false);
    }
  }

  /** Keynest answered, and not with what was asked for. {@code status} 200 is an answer that makes no sense. */
  static final class Refused extends Exception {
    private static final long serialVersionUID = 1L;
    final transient Http.Answer answer;

    private Refused(Http.Answer answer) {
      super(switch (answer.status()) {
        case 200 -> "Keynest's answer wasn't what was asked for";
        case 429 -> "Keynest asked to wait";
        case 502, 503, 504 -> "Keynest can't answer right now";
        default -> "Keynest refused a request (HTTP " + answer.status() + ")";
      }, null, false, false);
      this.answer = answer;
    }
  }

  /** @param name the helper's name as its owner gave it */
  record Session(String name, String expiresAt) {
  }

  /** Runs by ID with the task's name. */
  record Work(Map<String, String> check, Map<String, String> ready) {
  }

  private final Http http;
  private String session;

  HelperServer(Http http) {
    this.http = http;
  }

  /** The helper is stopping, so it waits only a few seconds for each answer. */
  void hurry() {
    http.hurry();
  }

  /** Exchanges the code that the owner pasted. It works once. */
  Session start(String typed) throws RunFailure {
    String code = typed == null ? "" : typed.strip();
    if (!CODE.matcher(code).matches())
      throw new RunFailure("that isn't a start code. It starts with keynest_start_ and comes from Agent tasks in your "
        + "Keynest's account settings");
    Http.Answer answer;
    try {
      answer = http.post(HELPER + "session", null, Json.write(Map.of("code", code)));
    } catch (Http.Unanswered unanswered) {
      throw new RunFailure(unanswered.getMessage() + ". Get a new start code and try again");
    }
    if (answer.status() == 200 && answer.body() instanceof Map<?, ?> made
      && made.get("session") instanceof String secret && SESSION.matcher(secret).matches()
      && made.get("name") instanceof String name && made.get("expiresAt") instanceof String expiresAt) {
      session = secret;
      return new Session(name, expiresAt);
    }
    throw new RunFailure(switch (answer.status()) {
      case 401 -> "this start code doesn't work. It works once and for 5 minutes. Get a new one. If you didn't use it "
        + "yourself, someone else did: starting this helper again ends theirs";
      case 404 -> "this address has no Keynest with agent runs turned on. Check " + Http.URL;
      case 429 -> "too many tries. Wait a minute, get a new start code and try again";
      case 502, 503, 504 -> "Keynest can't answer right now. Get a new start code and try again later";
      default -> "Keynest refused the start code (HTTP " + answer.status() + ")";
    });
  }

  /** Reports the whole list and answers with the state of each task. */
  Map<String, String> report(List<TaskFile.Task> tasks) throws Http.Unanswered, Over, Refused {
    Http.Answer answer = ask("tasks", Map.of("tasks", tasks.stream().map(TaskFile.Task::toJson).toList()));
    Map<String, String> states = new LinkedHashMap<>();
    if (answer.body() instanceof Map<?, ?> body && body.get("tasks") instanceof Map<?, ?> known)
      for (TaskFile.Task task : tasks)
        if (known.get(task.name()) instanceof String state)
          states.put(task.name(), state);
    return states;
  }

  /** What waits for this helper. */
  Work work() throws Http.Unanswered, Over, Refused {
    Http.Answer answer = ask("work", null);
    if (!(answer.body() instanceof Map<?, ?> body))
      throw new Refused(answer);
    return new Work(runs(body.get("check"), answer), runs(body.get("ready"), answer));
  }

  private static Map<String, String> runs(Object list, Http.Answer answer) throws Refused {
    Map<String, String> runs = new LinkedHashMap<>();
    if (!(list instanceof List<?> named))
      throw new Refused(answer);
    for (Object one : named) {
      // The ID goes into an address, so it has to be one.
      if (!(one instanceof Map<?, ?> fields) || !(fields.get("run") instanceof String run)
        || !RUN.matcher(run).matches() || !(fields.get("task") instanceof String task))
        throw new Refused(answer);
      runs.put(run, task);
    }
    return runs;
  }

  void files(String run, TaskFile.Task task, Fingerprints found) throws Http.Unanswered, Over, Refused {
    ask("runs/" + run + "/files", found(task, found));
  }

  /** The secrets of an approved run. Whatever this throws, the command must not start. */
  List<Secret> pickUp(String run, TaskFile.Task task, Fingerprints found) throws Http.Unanswered, Over, Refused {
    Http.Answer answer = ask("runs/" + run + "/pick-up", found(task, found));
    if (!(answer.body() instanceof Map<?, ?> body) || !run.equals(body.get("run"))
      || !(body.get("secrets") instanceof Map<?, ?> values) || !values.keySet().equals(Set.copyOf(task.secrets())))
      throw new Refused(answer);
    List<Secret> secrets = new ArrayList<>();
    for (String name : task.secrets()) {
      if (!(values.get(name) instanceof String value))
        throw new Refused(answer);
      secrets.add(new Secret(name, value));
    }
    return secrets;
  }

  /** @param exitCode {@code null} when the command never started */
  void ended(String run, Integer exitCode) throws Http.Unanswered, Over, Refused {
    ask("runs/" + run + "/end",
      exitCode == null ? Map.of("started", false) : Map.of("started", true, "exitCode", exitCode));
  }

  void close() throws Http.Unanswered, Over, Refused {
    ask("end", null);
  }

  private static Map<String, Object> found(TaskFile.Task task, Fingerprints found) {
    return Map.of("task", task.toJson(), "program", found.program(), "watched", found.watched());
  }

  private Http.Answer ask(String route, Map<String, Object> body) throws Http.Unanswered, Over, Refused {
    Http.Answer answer = http.post(HELPER + route, session, body == null ? null : Json.write(body));
    if (answer.status() == 401)
      throw new Over();
    if (answer.status() != 200 || !answer.json())
      throw new Refused(answer);
    return answer;
  }
}
