package dev.keynest.seal;

/** Envelope format versions a caller may allow when opening serialized bytes. Provisional library API until D6. */
public enum SealFormat {
  /** Seal v1 (ADR-0003): unauthenticated header. */
  V1,
  /** Seal v2 (ADR-0024): authenticated header, suite {@code 0x0001}. */
  V2
}
