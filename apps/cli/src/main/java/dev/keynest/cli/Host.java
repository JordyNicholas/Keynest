package dev.keynest.cli;

import java.nio.charset.Charset;
import java.util.Locale;
import java.util.Map;

/**
 * The machine as far as the choices of {@code keynest run} depend on it, so tests can stand in for each system.
 *
 * @param environment what {@code keynest} was started with
 * @param windows     whether names ignore case and commands are found through {@code PATHEXT}
 * @param encoding    how arguments and variables are written for a new program; not used on Windows, which takes UTF-16
 */
record Host(Map<String, String> environment, boolean windows, Charset encoding) {
  static Host current() {
    boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows");
    Charset encoding;
    try {
      encoding = Charset.forName(System.getProperty("sun.jnu.encoding", "UTF-8"));
    } catch (IllegalArgumentException unknown) {
      encoding = Charset.defaultCharset();
    }
    return new Host(System.getenv(), windows, encoding);
  }

  /** A variable's value, or {@code null} when it isn't set or is empty. */
  String variable(String name) {
    String value = environment.get(name);
    if (value == null && windows)
      value = environment.entrySet().stream().filter(entry -> entry.getKey().equalsIgnoreCase(name))
        .map(Map.Entry::getValue).findFirst().orElse(null);
    return value == null || value.isEmpty() ? null : value;
  }

  /** Whether a new program would get exactly this text. */
  boolean canPass(String text) {
    return text.indexOf('\0') < 0 && (windows || encoding.newEncoder().canEncode(text));
  }
}
