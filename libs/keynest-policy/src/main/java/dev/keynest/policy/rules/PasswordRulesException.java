package dev.keynest.policy.rules;

/**
 * A Password Rules string that cannot be read. The message names the problem and its position, never the whole input.
 */
public final class PasswordRulesException extends IllegalArgumentException {

  private static final long serialVersionUID = 1L;

  private final String code;
  private final int position;

  public PasswordRulesException(String code, int position, String message) {
    super(message + " (at character " + position + ")");
    this.code = code;
    this.position = position;
  }

  /** Stable reason code, for example {@code rules.unknown_property}. */
  public String code() {
    return code;
  }

  /** Zero-based character position of the problem. */
  public int position() {
    return position;
  }
}
