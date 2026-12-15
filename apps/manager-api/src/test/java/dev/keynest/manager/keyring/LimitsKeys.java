package dev.keynest.manager.keyring;

import java.security.SecureRandom;

/** Limits keys for tests outside the keyring package. */
public final class LimitsKeys {
  private LimitsKeys() {
  }

  /** A limits key from a fresh random environment key, as with the keyring off. */
  public static LimitsKey random() {
    byte[] bytes = new byte[32];
    new SecureRandom().nextBytes(bytes);
    return LimitsKey.fromEnvironment(new LegacyVaultKey("test-vault-key", bytes));
  }
}
