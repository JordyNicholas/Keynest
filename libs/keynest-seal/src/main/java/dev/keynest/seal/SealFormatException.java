package dev.keynest.seal;

/**
 * Envelope bytes are malformed, carry a version the caller did not allow, or a Seal v2 key ID is outside the format.
 * The message is fixed and never echoes bytes or field values (ADR-0024 §6). Provisional library API until D6.
 */
public final class SealFormatException extends IllegalArgumentException {
  private static final long serialVersionUID = 1L;

  public SealFormatException() {
    super("envelope format refused");
  }
}
