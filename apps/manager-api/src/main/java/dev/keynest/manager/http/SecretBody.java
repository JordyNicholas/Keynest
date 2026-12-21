package dev.keynest.manager.http;

import java.util.LinkedHashMap;
import java.util.Objects;

/**
 * A JSON answer that carries a secret (a generated password, an authenticator key, recovery codes, a password hash or
 * an opened demo value). It serializes like any map, but its {@code toString} names no value, so Spring's response
 * logging, a failure message or future code that prints the body cannot write the secret to a log (ADR-0033 §5, T11).
 */
public final class SecretBody extends LinkedHashMap<String, Object> {
  private static final long serialVersionUID = 1L;

  private SecretBody() {
  }

  /** Name and value pairs, in order; a key may not repeat and no value may be null. */
  public static SecretBody of(Object... namesAndValues) {
    if (namesAndValues.length == 0 || namesAndValues.length % 2 != 0)
      throw new IllegalArgumentException("names and values come in pairs");
    var body = new SecretBody();
    for (int i = 0; i < namesAndValues.length; i += 2) {
      String name = (String) Objects.requireNonNull(namesAndValues[i], "name");
      if (body.put(name, Objects.requireNonNull(namesAndValues[i + 1], name)) != null)
        throw new IllegalArgumentException("repeated name");
    }
    return body;
  }

  @Override
  public String toString() {
    return "SecretBody[redacted]";
  }
}
