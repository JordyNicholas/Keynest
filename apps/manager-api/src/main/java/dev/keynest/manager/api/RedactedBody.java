package dev.keynest.manager.api;

import java.util.LinkedHashMap;

/**
 * A JSON answer that never shows its values as text: Spring's own debug logging prints the objects it writes, and these
 * answers hold tokens, secrets or names the owner chose (ADR-0033 §5, ADR-0043 §6).
 */
final class RedactedBody extends LinkedHashMap<String, Object> {
  private static final long serialVersionUID = 1L;

  RedactedBody with(String field, Object value) {
    put(field, value);
    return this;
  }

  @Override
  public String toString() {
    return "RedactedBody[redacted]";
  }
}
