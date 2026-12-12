package dev.keynest.manager.keyring;

/**
 * The keyring file cannot be used. The messages are fixed: they never carry file bytes, key bytes or the offending
 * value, and the exception records no stack trace. A refused file is never regenerated.
 */
public final class KeyringFileException extends RuntimeException {

  /** Why the file was refused. */
  public enum Reason {
    /** The SHA-256 checksum does not match: the file is damaged or was edited. */
    BAD_CHECKSUM("keyring file refused: the checksum does not match; restore the keyring backup"),
    /** The file is not a keyring file, or its version or mode is not supported. */
    NOT_A_KEYRING("keyring file refused: it is not a keyring file of a supported version"),
    /** The file is structurally broken. */
    MALFORMED("keyring file refused: the file is malformed"),
    /** The file parses but breaks a keyring invariant. */
    INVALID("keyring file refused: its keys break the keyring rules");

    private final String message;

    Reason(String message) {
      this.message = message;
    }
  }

  private final Reason reason;

  public KeyringFileException(Reason reason) {
    super(reason.message, null, false, false);
    this.reason = reason;
  }

  public Reason reason() {
    return reason;
  }
}
