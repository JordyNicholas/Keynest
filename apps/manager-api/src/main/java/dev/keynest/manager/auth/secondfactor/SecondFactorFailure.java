package dev.keynest.manager.auth.secondfactor;

/** A fixed refusal of an account second-factor route (ADR-0029 §2). The message is the code; nothing else is said. */
public final class SecondFactorFailure extends RuntimeException {
  private static final long serialVersionUID = 1L;

  public enum Code {
    SECOND_FACTOR_INVALID_REQUEST(400), SECOND_FACTOR_SESSION_REQUIRED(401), SECOND_FACTOR_REAUTH_FAILED(
      403), SECOND_FACTOR_CODE_INVALID(403), SECOND_FACTOR_UNAVAILABLE(404), SECOND_FACTOR_ALREADY_ON(
        409), SECOND_FACTOR_NOT_ON(
          409), SECOND_FACTOR_SETUP_REQUIRED(409), SECOND_FACTOR_REQUEST_TOO_LARGE(413), SECOND_FACTOR_FAILED(503),
    /** Too many wrong authenticator codes in a row: codes are not taken here until a sign-in with a code or a passkey. */
    SECOND_FACTOR_CODES_CLOSED(403),
    /** ADR-0034 §1: Passkey required is on, so an authenticator code is not taken here. */
    SECOND_FACTOR_PASSKEY_REQUIRED(403),
    /** ADR-0034: passkeys are off on this installation (no browser sessions or origin). */
    PASSKEY_UNAVAILABLE(404),
    /** The passkey routes take a browser session only (ADR-0034 §2). */
    PASSKEY_BROWSER_SESSION_REQUIRED(403),
    /** A passkey response that was malformed, for another step or challenge, or did not verify. */
    PASSKEY_INVALID(403),
    /** No such passkey on this account. */
    PASSKEY_NOT_FOUND(404),
    /** The account has no passkey to use for this step. */
    PASSKEY_NONE(409),
    /** Ten passkeys already (ADR-0034 §4). */
    PASSKEY_LIMIT(409),
    /** This authenticator's passkey is already registered. */
    PASSKEY_ALREADY_ADDED(409),
    /** The last passkey stays while Passkey required is on (ADR-0034 §1). */
    PASSKEY_LAST_REQUIRED(409);

    private final int status;

    Code(int status) {
      this.status = status;
    }

    public int status() {
      return status;
    }
  }

  private final Code code;
  private final boolean spent;

  public SecondFactorFailure(Code code) {
    this(code, false);
  }

  private SecondFactorFailure(Code code, boolean spent) {
    super(code.name(), null, false, false);
    this.code = code;
    this.spent = spent;
  }

  /**
   * A refusal after which the account transaction still commits, so a passkey challenge it spent stays spent (ADR-0034
   * §4: single use, right or wrong) and a wrong code stays counted. Only raised before the route changes anything else.
   */
  static SecondFactorFailure spent(Code code) {
    return new SecondFactorFailure(code, true);
  }

  boolean keepsSpentChallenge() {
    return spent;
  }

  public Code code() {
    return code;
  }
}
