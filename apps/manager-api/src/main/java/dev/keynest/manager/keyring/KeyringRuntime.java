package dev.keynest.manager.keyring;

import dev.keynest.manager.state.StateDirectory;

import java.nio.file.Path;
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

  private KeyringRuntime(StateDirectory stateDirectory, KeyringFile keyring, Path keyringFile,
    LegacyVaultKey legacyKey) {
    this.stateDirectory = stateDirectory;
    this.keyring = keyring;
    this.keyringFile = keyringFile;
    this.legacyKey = legacyKey;
  }

  static KeyringRuntime off(LegacyVaultKey environmentKey) {
    return new KeyringRuntime(null, null, null, environmentKey);
  }

  static KeyringRuntime on(StateDirectory stateDirectory, KeyringBootstrap.Result opened) {
    MasterKey legacy = opened.keyring().legacy().orElseThrow();
    byte[] key = legacy.keyCopy();
    try {
      return new KeyringRuntime(stateDirectory, opened.keyring(), opened.file(), new LegacyVaultKey(legacy.id(), key));
    } finally {
      java.util.Arrays.fill(key, (byte) 0);
    }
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

  /** The key items are written and read with in this slice. */
  public LegacyVaultKey legacyKey() {
    return legacyKey;
  }

  @Override
  public void close() {
    legacyKey.destroy();
    if (keyring != null)
      keyring.destroy();
    if (stateDirectory != null)
      stateDirectory.close();
  }
}
