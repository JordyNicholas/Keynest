package dev.keynest.manager.anchor;

import java.util.Objects;

/**
 * An anchor log cannot be trusted or written. The message is fixed per reason and never carries file contents, item
 * details or key material.
 */
public final class AnchorLogException extends IllegalStateException {

  /** Why a log was refused. */
  public enum Reason {
    /**
     * A complete record has a bad MAC, or a frame has a length or kind no writer produces: someone changed the log
     * (ADR-0025 §2).
     */
    TAMPERED("anchor log refused: a record fails its integrity or framing check"),
    /** The keyring lacks the master key the log names (ADR-0026 §5, {@code unverifiable log}). */
    UNVERIFIABLE("anchor log refused: the keyring lacks the master key this log names (unverifiable log)"),
    /** The log authenticates but breaks the format's rules. */
    MALFORMED("anchor log refused: its records break the log format"),
    /** The log could not be written, or changed under this process. */
    UNWRITABLE("anchor log refused: it cannot be written");

    private final String message;

    Reason(String message) {
      this.message = message;
    }

    public String message() {
      return message;
    }
  }

  private final Reason reason;

  public AnchorLogException(Reason reason) {
    super(Objects.requireNonNull(reason, "reason").message());
    this.reason = reason;
  }

  public AnchorLogException(Reason reason, Throwable cause) {
    super(Objects.requireNonNull(reason, "reason").message(), cause);
    this.reason = reason;
  }

  public Reason reason() {
    return reason;
  }
}
