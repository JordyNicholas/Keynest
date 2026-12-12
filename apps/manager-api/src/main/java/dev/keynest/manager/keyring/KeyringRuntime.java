package dev.keynest.manager.keyring;

import dev.keynest.manager.state.StateDirectory;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.Optional;

/**
 * What startup opened: with the keyring on, the locked state directory and the keyring file; with it off, nothing but
 * the environment key. {@link #close()} releases the state directory lock and clears held key bytes.
 */
public final class KeyringRuntime implements AutoCloseable {

  private final StateDirectory stateDirectory;
  private final KeyringFile keyring;
  private final Path keyringFile;
  private final LegacyVaultKey legacyKey;
  private final boolean dataKeyWrites;

  private KeyringRuntime(StateDirectory stateDirectory, KeyringFile keyring, Path keyringFile, LegacyVaultKey legacyKey,
    boolean dataKeyWrites) {
    this.stateDirectory = stateDirectory;
    this.keyring = keyring;
    this.keyringFile = keyringFile;
    this.legacyKey = legacyKey;
    this.dataKeyWrites = dataKeyWrites;
  }

  static KeyringRuntime off(LegacyVaultKey environmentKey) {
    return new KeyringRuntime(null, null, null, environmentKey, false);
  }

  /**
   * @param dataKeyWrites  whether new items are sealed with per-user data keys: true once no stored item uses the legacy
   *                       key (ADR-0026 §4)
   */
  static KeyringRuntime on(StateDirectory stateDirectory, KeyringBootstrap.Result opened, boolean dataKeyWrites) {
    return on(stateDirectory, opened, dataKeyWrites, false);
  }

  /**
   * @param legacyRefused  the legacy floor is raised (ADR-0026 §4): the legacy key is not loaded, and every write uses a
   *                       data key
   */
  static KeyringRuntime on(StateDirectory stateDirectory, KeyringBootstrap.Result opened, boolean dataKeyWrites,
    boolean legacyRefused) {
    if (legacyRefused && !dataKeyWrites)
      throw new IllegalStateException("keyring refused: the legacy floor needs data key writes");
    Optional<MasterKey> legacy = legacyRefused ? Optional.empty() : opened.keyring().legacy();
    if (!dataKeyWrites && legacy.isEmpty())
      throw new IllegalStateException("keyring refused: legacy writes need the legacy key");
    LegacyVaultKey legacyKey = null;
    if (legacy.isPresent()) {
      byte[] key = legacy.get().keyCopy();
      try {
        legacyKey = new LegacyVaultKey(legacy.get().id(), key);
      } finally {
        Arrays.fill(key, (byte) 0);
      }
    }
    return new KeyringRuntime(stateDirectory, opened.keyring(), opened.file(), legacyKey, dataKeyWrites);
  }

  public boolean enabled() {
    return keyring != null;
  }

  /** The keyring file, when the keyring is on. */
  public Optional<KeyringFile> keyring() {
    return Optional.ofNullable(keyring);
  }

  /** Where the keyring file lives, when the keyring is on. */
  public Optional<Path> keyringFile() {
    return Optional.ofNullable(keyringFile);
  }

  /** The legacy key: the environment key with the keyring off, the keyring's imported key with it on, if it has one. */
  public Optional<LegacyVaultKey> legacyKey() {
    return Optional.ofNullable(legacyKey);
  }

  /** Whether new items are sealed with per-user data keys. */
  public boolean dataKeyWrites() {
    return dataKeyWrites;
  }

  @Override
  public void close() {
    if (legacyKey != null)
      legacyKey.destroy();
    if (keyring != null)
      keyring.destroy();
    if (stateDirectory != null)
      stateDirectory.close();
  }
}
