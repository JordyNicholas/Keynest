package dev.keynest.manager.auth.secondfactor;

/** A fixed refusal of an account second-factor route (ADR-0029 §2). The message is the code; nothing else is said. */
public final class SecondFactorFailure extends RuntimeException {
  private static final long serialVersionUID = 1L;

  public enum Code {
    SECOND_FACTOR_INVALID_REQUEST(400), SECOND_FACTOR_SESSION_REQUIRED(401), SECOND_FACTOR_REAUTH_FAILED(
      403), SECOND_FACTOR_CODE_INVALID(403), SECOND_FACTOR_UNAVAILABLE(404), SECOND_FACTOR_ALREADY_ON(
        409), SECOND_FACTOR_NOT_ON(
          409), SECOND_FACTOR_SETUP_REQUIRED(409), SECOND_FACTOR_REQUEST_TOO_LARGE(413), SECOND_FACTOR_FAILED(503);

    private final int status;

    Code(int status) {
      this.status = status;
    }

    public int status() {
      return status;
    }
  }

  private final Code code;

  public SecondFactorFailure(Code code) {
    super(code.name(), null, false, false);
    this.code = code;
  }

  public Code code() {
    return code;
  }
}
