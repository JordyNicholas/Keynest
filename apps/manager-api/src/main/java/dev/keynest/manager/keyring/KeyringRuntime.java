package dev.keynest.manager.keyring;

import dev.keynest.manager.anchor.AnchorLog;
import dev.keynest.manager.state.StateDirectory;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.Optional;

/**
 * What startup opened: with the keyring on, the locked state directory and the keyring file; with it off, nothing but
 * the environment key. {@link #close()} releases the state directory lock and clears held key bytes. The keyring itself
 * is held by a {@link KeyringHolder}, which a scheduled rotation updates (ADR-0026 §3).
 */
public final class KeyringRuntime implements AutoCloseable {

  private final StateDirectory stateDirectory;
  private final KeyringHolder keyring;
  private final Path keyringFile;
  private final LegacyVaultKey legacyKey;
  private final boolean dataKeyWrites;
  private final boolean legacyRefused;
  private final KeyringFileCodec codec;

  private KeyringRuntime(StateDirectory stateDirectory, KeyringFile keyring, Path keyringFile, LegacyVaultKey legacyKey,
    boolean dataKeyWrites, boolean legacyRefused, KeyringFileCodec codec) {
    this.legacyRefused = legacyRefused;
    this.codec = codec;
    this.stateDirectory = stateDirectory;
    this.keyring = keyring == null ? null : new KeyringHolder(keyring);
    this.keyringFile = keyringFile;
    this.legacyKey = legacyKey;
    this.dataKeyWrites = dataKeyWrites;
  }

  static KeyringRuntime off(LegacyVaultKey environmentKey) {
    return new KeyringRuntime(null, null, null, environmentKey, false, false, KeyringFileCodec.plain());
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
    return on(stateDirectory, opened, dataKeyWrites, legacyRefused, KeyringFileCodec.plain());
  }

  /**
   * @param codec  how the keyring file is written (ADR-0026 §2, unlock at startup); the runtime closes it, which clears
   *               the key derived from the unlock secret
   */
  static KeyringRuntime on(StateDirectory stateDirectory, KeyringBootstrap.Result opened, boolean dataKeyWrites,
    boolean legacyRefused, KeyringFileCodec codec) {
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
    return new KeyringRuntime(stateDirectory, opened.keyring(), opened.file(), legacyKey, dataKeyWrites, legacyRefused,
      codec);
  }

  public boolean enabled() {
    return keyring != null;
  }

  /**
   * The keyring in use now, when the keyring is on. A scheduled rotation replaces it while the API runs and then clears
   * the old one, so key bytes are read through {@link #holder()}.
   */
  public Optional<KeyringFile> keyring() {
    return Optional.ofNullable(keyring).map(KeyringHolder::current);
  }

  /** The holder of the keyring in use, when the keyring is on. */
  Optional<KeyringHolder> holder() {
    return Optional.ofNullable(keyring);
  }

  /** The locked state directory, when the keyring is on. */
  Optional<StateDirectory> stateDirectory() {
    return Optional.ofNullable(stateDirectory);
  }

  /**
   * The rollback anchor's logs in the state directory, keyed by the keyring's master keys (ADR-0025 §2), when the keyring
   * is on. With the keyring off there is no state directory, so there is no anchor either (D21).
   */
  public Optional<AnchorLog> anchorLog() {
    if (keyring == null)
      return Optional.empty();
    return Optional.of(new AnchorLog(stateDirectory, new KeyringAnchorKeys(keyring)));
  }

  /** How the keyring file is written: in the default mode, or sealed under the unlock secret's key. */
  KeyringFileCodec codec() {
    return codec;
  }

  /** Where the keyring file lives, when the keyring is on. */
  public Optional<Path> keyringFile() {
    return Optional.ofNullable(keyringFile);
  }

  /** The legacy key: the environment key with the keyring off, the keyring's imported key with it on, if it has one. */
  public Optional<LegacyVaultKey> legacyKey() {
    return Optional.ofNullable(legacyKey);
  }

  /**
   * Whether the legacy floor is in force for this run: set by the operator, or raised by Manager at an earlier start
   * (ADR-0033 §5, T05).
   */
  public boolean legacyRefused() {
    return legacyRefused;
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
      keyring.close();
    codec.close();
    if (stateDirectory != null)
      stateDirectory.close();
  }
}
