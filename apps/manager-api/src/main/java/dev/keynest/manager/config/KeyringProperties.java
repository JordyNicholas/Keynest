package dev.keynest.manager.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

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

  private final Cache cache = new Cache();

  public Cache getCache() {
    return cache;
  }

  public boolean isEnabled() {
    return enabled;
  }

  public void setEnabled(boolean enabled) {
    this.enabled = enabled;
  }

  /** The in-memory cache of unwrapped data keys (ADR-0026 §1). */
  public static class Cache {

    /** The most unwrapped data keys held at once. */
    private int maxEntries = 1024;

    /** How long an unused data key stays cached. */
    private Duration idleTimeout = Duration.ofMinutes(10);

    public int getMaxEntries() {
      return maxEntries;
    }

    public void setMaxEntries(int maxEntries) {
      this.maxEntries = maxEntries;
    }

    public Duration getIdleTimeout() {
      return idleTimeout;
    }

    public void setIdleTimeout(Duration idleTimeout) {
      this.idleTimeout = idleTimeout;
    }
  }
}
