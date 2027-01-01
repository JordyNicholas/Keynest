package dev.keynest.manager.runtoken;

import java.util.Set;
import java.util.regex.Pattern;

/**
 * Which environment variables a run token may set (ADR-0043 §3): capitals only, because Windows treats {@code Path} and
 * {@code PATH} as one, and none that changes how programs load or start.
 */
public final class RunVariableNames {
  private static final Pattern FORM = Pattern.compile("[A-Z_][A-Z0-9_]{0,63}");
  private static final Set<String> REFUSED = Set.of("PATH", "PATHEXT", "COMSPEC", "SHELL", "IFS", "ENV", "BASH_ENV",
    "NODE_OPTIONS", "JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS", "PERL5OPT", "PERL5LIB", "RUBYOPT",
    "RUBYLIB");
  private static final Set<String> REFUSED_PREFIXES = Set.of("KEYNEST_", "LD_", "DYLD_", "PYTHON");

  private RunVariableNames() {
  }

  public static boolean allowed(String name) {
    return name != null && FORM.matcher(name).matches() && !REFUSED.contains(name)
      && REFUSED_PREFIXES.stream().noneMatch(name::startsWith);
  }
}
