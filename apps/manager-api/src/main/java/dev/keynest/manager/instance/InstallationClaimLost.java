package dev.keynest.manager.instance;

/** A vault write or keyring job refused because this instance no longer holds the installation claim (ADR-0027 §8). */
public final class InstallationClaimLost extends RuntimeException {
  private static final long serialVersionUID = 1L;

  InstallationClaimLost() {
    super("vault write refused: this instance no longer holds the installation claim");
  }
}
