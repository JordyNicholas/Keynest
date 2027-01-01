package dev.keynest.manager.run;

import java.util.List;

/**
 * A fixed refusal of the run token routes (ADR-0043 §4 and §5). The message is the code. {@code affected} holds only what
 * the caller already sent or, on the run route, the names of the variables that could not be filled.
 */
public final class RunTokenFailure extends RuntimeException {
  private static final long serialVersionUID = 1L;

  public enum Code {
    RUN_TOKEN_INVALID_REQUEST(400), RUN_TOKEN_REQUEST_TOO_LARGE(413),
    /** The operator has not turned run tokens on. */
    RUN_TOKENS_DISABLED(404),
    /** Making a token needs a browser session. */
    RUN_TOKEN_SESSION_REQUIRED(403),
    /** The session or the password changed meanwhile. */
    RUN_TOKEN_SESSION_ENDED(401),
    /** A variable name that isn't allowed. */
    RUN_TOKEN_VARIABLE_REFUSED(400),
    /** Items that aren't in the Vault, can't be read, or are of a kind a token never covers. */
    RUN_TOKEN_ITEMS_REFUSED(409),
    /** The owner has as many tokens as allowed. */
    RUN_TOKEN_LIMIT(409), RUN_TOKEN_PASSWORD_INCORRECT(403), RUN_TOKEN_PASSWORD_BUSY(503),
    /** Two-step sign-in is on and neither a code nor a passkey came. */
    RUN_TOKEN_CODE_REQUIRED(403), RUN_TOKEN_CODE_INCORRECT(403), RUN_TOKEN_CODE_ALREADY_USED(403),
    /** Passkey required is on, so a code isn't taken. */
    RUN_TOKEN_PASSKEY_REQUIRED(403), RUN_TOKEN_PASSKEY_INCORRECT(403),
    /** Five wrong answers: closed until a sign-in with a code or a passkey, or a passkey on another account step. */
    RUN_TOKEN_CONFIRMATION_CLOSED(403),
    /** The key that would protect it is the public demo key. */
    RUN_TOKEN_DEMO_KEY(409),
    /** The keyring is on but this installation doesn't write with per-user data keys yet. */
    RUN_TOKEN_CUSTODY_NOT_READY(409), RUN_TOKEN_MISSING(404), RUN_TOKEN_FAILED(503),
    /** Too many wrong passwords in this browser session, over all its password steps (ADR-0033 §2). */
    RATE_LIMITED(429),
    /** The run route: at least one secret can't be given, so none is. */
    RUN_SECRET_UNAVAILABLE(409),
    /** The run route: the token was used too often. */
    RUN_RATE_LIMITED(429),
    /** The run route: something the check depends on can't answer now; trying later can help. */
    RUN_UNAVAILABLE(503);

    private final int status;

    Code(int status) {
      this.status = status;
    }

    public int status() {
      return status;
    }
  }

  private final Code code;
  private final transient List<String> affected;
  private final String retryAfter;

  public RunTokenFailure(Code code) {
    this(code, List.of());
  }

  RunTokenFailure(Code code, List<String> affected) {
    this(code, affected, null);
  }

  private RunTokenFailure(Code code, List<String> affected, String retryAfter) {
    super(code.name(), null, false, false);
    this.code = code;
    this.affected = List.copyOf(affected);
    this.retryAfter = retryAfter;
  }

  /** Too many wrong passwords; {@code retryAfter} is the limiter's seconds to wait and may be missing. */
  static RunTokenFailure limited(String retryAfter) {
    return new RunTokenFailure(Code.RATE_LIMITED, List.of(), retryAfter);
  }

  public Code code() {
    return code;
  }

  /** Seconds to wait, with {@code RATE_LIMITED} only. */
  public String retryAfter() {
    return retryAfter;
  }

  public List<String> affected() {
    return affected == null ? List.of() : affected;
  }
}
