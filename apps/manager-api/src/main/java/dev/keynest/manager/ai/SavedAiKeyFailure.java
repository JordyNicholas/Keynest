package dev.keynest.manager.ai;

/** A fixed refusal of the saved-key account routes (ADR-0041 §4). The message is the code; nothing else is said. */
public final class SavedAiKeyFailure extends RuntimeException {
  private static final long serialVersionUID = 1L;

  public enum Code {
    AI_KEY_INVALID_REQUEST(400), AI_KEY_REQUEST_TOO_LARGE(413), AI_SAVED_KEYS_DISABLED(503),
    /** Saving and confirming need a browser session. */
    AI_KEY_SESSION_REQUIRED(403),
    /** There is no saved key for this provider to remove. */
    AI_SAVED_KEY_MISSING(404),
    /** Two-step sign-in is off. */
    AI_KEY_SECOND_FACTOR_OFF(409),
    /** This session has not proven the password with a code or a passkey in the last five minutes. */
    AI_KEY_PROOF_REQUIRED(403),
    /** The provider did not accept the key, so it was not saved. */
    AI_KEY_NOT_ACCEPTED(400),
    /** The key that would protect it is the public demo key. */
    AI_KEY_DEMO_KEY(409),
    /** The keyring is on but this installation doesn't write with per-user data keys yet. */
    AI_KEY_CUSTODY_NOT_READY(409),
    /** The session or the password changed meanwhile. */
    AI_KEY_SESSION_ENDED(401), AI_KEY_FAILED(503);

    private final int status;

    Code(int status) {
      this.status = status;
    }

    public int status() {
      return status;
    }
  }

  private final Code code;

  public SavedAiKeyFailure(Code code) {
    super(code.name(), null, false, false);
    this.code = code;
  }

  public Code code() {
    return code;
  }
}
