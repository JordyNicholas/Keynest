package dev.keynest.manager.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The keyring (ADR-0026 §2) and the Keynest state directory that holds it (ADR-0025 §2).
 *
 * <p>
 * ADR-0026 makes the keyring the default. During the first implementation slice it stays off by default, so that each
 * pull request ships a complete, reversible step; the last pull request of the slice turns it on.
 */
@ConfigurationProperties(prefix = "keynest.keyring")
public class KeyringProperties {

  /** With {@code false}, the vault key lives only in {@code keynest.vault.key-hex}, as before ADR-0026. */
  private boolean enabled;

  public boolean isEnabled() {
    return enabled;
  }

  public void setEnabled(boolean enabled) {
    this.enabled = enabled;
  }
}
