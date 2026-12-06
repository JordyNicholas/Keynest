package dev.keynest.seal;

/**
 * A Seal v2 envelope did not authenticate. A wrong key, a wrong caller AAD and a tampered header, nonce, ciphertext or
 * tag all give this same failure (ADR-0024 §6). Provisional library API until D6.
 */
public final class SealAuthenticationException extends IllegalArgumentException {
  private static final long serialVersionUID = 1L;

  public SealAuthenticationException() {
    super("Seal v2 authentication failed");
  }
}
