package dev.keynest.manager.state;

/** A state directory check failed. The message names the check and never carries file contents. */
public final class StateDirectoryException extends IllegalStateException {

  public StateDirectoryException(String message) {
    super(message);
  }

  public StateDirectoryException(String message, Throwable cause) {
    super(message, cause);
  }
}
