package dev.keynest.manager.helper;

import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

/** What an owner calls a helper, such as Office PC (ADR-0047 §6). */
final class HelperNames {
  static final int MAX = 40;
  private static final Pattern SPACES = Pattern.compile("\\s+");

  private HelperNames() {
  }

  /** The name as it is kept, or {@code null} when it isn't allowed. */
  static String clean(String name) {
    if (name == null)
      return null;
    String clean = SPACES.matcher(name.strip()).replaceAll(" ");
    return clean.isEmpty() || !TaskEntry.plain(clean, MAX) ? null : clean;
  }

  static byte[] bytes(String name) {
    return name.getBytes(StandardCharsets.UTF_8);
  }

  static String text(byte[] bytes) {
    return new String(bytes, StandardCharsets.UTF_8);
  }
}
