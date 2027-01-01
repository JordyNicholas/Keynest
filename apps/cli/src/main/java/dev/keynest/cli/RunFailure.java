package dev.keynest.cli;

/** Why {@code keynest} stops by itself, with the exit code and a message that never holds a secret or the token. */
final class RunFailure extends Exception {
  private static final long serialVersionUID = 1L;
  /** Keynest failed: nothing was started. The same codes as {@code docker run}. */
  static final int FAILED = 125;
  static final int CANNOT_START = 126;
  static final int NOT_FOUND = 127;

  private final int exitCode;

  RunFailure(String message) {
    this(FAILED, message);
  }

  RunFailure(int exitCode, String message) {
    super(message, null, false, false);
    this.exitCode = exitCode;
  }

  int exitCode() {
    return exitCode;
  }
}
