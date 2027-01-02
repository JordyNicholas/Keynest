package dev.keynest.cli;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** The one request {@code keynest run} makes (ADR-0043 §4 and §7), and what its answers mean. */
final class KeynestServer {
  static final String PATH = "/api/v1/run/secrets";
  private static final int MAX_SECRETS = 25;

  private final Http http;

  private KeynestServer(Http http) {
    this.http = http;
  }

  static KeynestServer from(Host host, Duration patience) throws RunFailure {
    return new KeynestServer(Http.from(host, patience));
  }

  /** The token's secrets. One try, so a sleeping server has the whole patience to start. */
  List<Secret> secrets(String token) throws RunFailure {
    try {
      return understood(http.post(PATH, token, null));
    } catch (Http.Unanswered unanswered) {
      throw new RunFailure(unanswered.getMessage() + ". Nothing was started");
    }
  }

  private static List<Secret> understood(Http.Answer answer) throws RunFailure {
    Object body = answer.body();
    String code = answer.error();
    switch (answer.status()) {
      case 200 -> {
        if (!answer.json())
          throw unexpected();
        return secretsOf(body);
      }
      case 401 -> throw new RunFailure("Keynest doesn't accept this run token. It may have expired or been revoked");
      case 404 -> throw new RunFailure(code.equals("RUN_TOKENS_DISABLED")
        ? "run tokens are turned off on this Keynest server"
        : "this address has no Keynest with run tokens. Check " + Http.URL);
      case 409 -> throw new RunFailure("these variables can't be filled, so nothing was started: " + affected(body)
        + ". Their items may be deleted. Make a new token without them");
      case 429 -> throw new RunFailure("this token or address was used too often"
        + (answer.retryAfter().matches("[0-9]{1,5}") ? ". Try again in " + answer.retryAfter() + " seconds" : ""));
      case 502, 503, 504 -> throw new RunFailure("Keynest can't answer right now. Try again later");
      default -> {
        if (answer.status() / 100 == 3)
          throw new RunFailure(
            "this address leads somewhere else, and keynest doesn't follow. Set " + Http.URL + " to the final address");
        throw new RunFailure("Keynest refused the request (HTTP " + answer.status() + ")");
      }
    }
  }

  private static String affected(Object body) {
    List<String> names = new ArrayList<>();
    if (body instanceof Map<?, ?> map && map.get("variables") instanceof List<?> variables)
      for (Object name : variables)
        if (name instanceof String text && VariableNames.allowed(text))
          names.add(text);
    return names.isEmpty() ? "unknown" : String.join(", ", names);
  }

  /** Checked again before use, so a wrong server can't set a variable that changes how programs start. */
  private static List<Secret> secretsOf(Object body) throws RunFailure {
    if (!(body instanceof Map<?, ?> map) || !(map.get("secrets") instanceof List<?> list) || list.isEmpty()
      || list.size() > MAX_SECRETS)
      throw unexpected();
    List<Secret> secrets = new ArrayList<>();
    Set<String> names = new HashSet<>();
    for (Object entry : list) {
      if (!(entry instanceof Map<?, ?> secret) || !(secret.get("name") instanceof String name)
        || !(secret.get("value") instanceof String value))
        throw unexpected();
      if (!VariableNames.allowed(name) || !names.add(name))
        throw new RunFailure("the server sent a variable name that isn't allowed, so nothing was started");
      secrets.add(new Secret(name, value));
    }
    return secrets;
  }

  private static RunFailure unexpected() {
    return new RunFailure("the answer isn't Keynest's. Check " + Http.URL);
  }
}
