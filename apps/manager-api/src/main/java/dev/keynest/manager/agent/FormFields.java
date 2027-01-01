package dev.keynest.manager.agent;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The parameters of an approval request or of a form body, read strictly: bad encoding is refused, and a name that
 * appears twice is remembered, so nobody can choose which of two values Keynest and the agent each believe.
 */
public final class FormFields {
  private final Map<String, String> values;
  private final Set<String> repeated;

  private FormFields(Map<String, String> values, Set<String> repeated) {
    this.values = Collections.unmodifiableMap(values);
    this.repeated = Collections.unmodifiableSet(repeated);
  }

  /** Empty when the text isn't well-formed {@code application/x-www-form-urlencoded}. */
  public static Optional<FormFields> parse(String encoded) {
    Map<String, String> values = new LinkedHashMap<>();
    Set<String> repeated = new HashSet<>();
    if (encoded == null)
      return Optional.empty();
    for (String pair : encoded.split("&", -1)) {
      if (pair.isEmpty())
        continue;
      int equals = pair.indexOf('=');
      String name = decode(equals < 0 ? pair : pair.substring(0, equals));
      String value = decode(equals < 0 ? "" : pair.substring(equals + 1));
      if (name == null || value == null)
        return Optional.empty();
      if (values.putIfAbsent(name, value) != null)
        repeated.add(name);
    }
    return Optional.of(new FormFields(values, repeated));
  }

  /** The value, or {@code null} when it is absent or empty; OAuth treats both alike. */
  public String get(String name) {
    String value = values.get(name);
    return value == null || value.isEmpty() ? null : value;
  }

  public boolean has(String name) {
    return values.containsKey(name);
  }

  boolean repeats(String name) {
    return repeated.contains(name);
  }

  public boolean anyRepeated() {
    return !repeated.isEmpty();
  }

  /** Never the values: they can hold a code or a token. */
  @Override
  public String toString() {
    return "FormFields[" + values.size() + "]";
  }

  private static String decode(String text) {
    byte[] bytes = new byte[text.length()];
    int length = 0;
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      if (c == '+')
        bytes[length++] = ' ';
      else if (c == '%') {
        int high = i + 2 <= text.length() - 1 ? Character.digit(text.charAt(i + 1), 16) : -1;
        int low = i + 2 <= text.length() - 1 ? Character.digit(text.charAt(i + 2), 16) : -1;
        if (high < 0 || low < 0)
          return null;
        bytes[length++] = (byte) (high << 4 | low);
        i += 2;
      } else if (c > 0x20 && c < 0x7f)
        bytes[length++] = (byte) c;
      else
        return null;
    }
    try {
      String decoded = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes, 0, length)).toString();
      return decoded.indexOf('\0') >= 0 ? null : decoded;
    } catch (CharacterCodingException malformed) {
      return null;
    }
  }
}
