package dev.keynest.cli;

import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/** The command's environment: what it would have had, plus the secrets, minus the run token (ADR-0043 §7). */
final class ChildEnvironment {
  private ChildEnvironment() {
  }

  /** Changes {@code environment} in place, because {@link ProcessBuilder} keeps the bytes of values it isn't asked about. */
  static void prepare(Map<String, String> environment, List<Secret> secrets, Host host, Consumer<String> messages)
    throws RunFailure {
    for (Secret secret : secrets)
      if (!host.canPass(secret.value()))
        throw new RunFailure(
          "the secret for " + secret.name() + " has a character this system's language setting can't "
            + "pass on, so nothing was started. On Linux, set LC_ALL=C.UTF-8");
    remove(environment, TokenSource.TOKEN, host);
    remove(environment, TokenSource.TOKEN_FILE, host);
    // The java launcher adds this on macOS.
    environment.keySet().removeIf(name -> name.startsWith("JAVA_MAIN_CLASS_"));
    for (Secret secret : secrets) {
      if (remove(environment, secret.name(), host))
        messages.accept(secret.name() + " was already set; the command gets the one from Keynest");
      environment.put(secret.name(), secret.value());
    }
  }

  private static boolean remove(Map<String, String> environment, String name, Host host) {
    return environment.keySet().removeIf(set -> host.windows() ? set.equalsIgnoreCase(name) : set.equals(name));
  }
}
