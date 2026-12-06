package dev.keynest.seal;

/**
 * A Seal v2 envelope or header input is malformed. The message is fixed and never echoes bytes or field values
 * (ADR-0024 §6).
 */
public final class SealFormatException extends IllegalArgumentException {
  private static final long serialVersionUID = 1L;

  public SealFormatException() {
    super("malformed Seal v2 envelope");
  }
}
