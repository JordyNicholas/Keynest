package dev.keynest.manager.keyring;

import dev.keynest.manager.anchor.AnchorMasterKeys;

import java.util.Objects;
import java.util.Optional;

/**
 * The anchor's view of one keyring file, for the keyring's own anchor steps (ADR-0026 §3 steps 3 and 4, §5): at
 * startup before the holder exists, and for a merged keyring during a restore. The caller keeps {@code keyring} alive
 * while it is used.
 */
final class KeyringFileAnchorKeys implements AnchorMasterKeys {

  private final KeyringFile keyring;

  KeyringFileAnchorKeys(KeyringFile keyring) {
    this.keyring = Objects.requireNonNull(keyring, "keyring");
  }

  @Override
  public String activeKeyId() {
    return keyring.active().id();
  }

  @Override
  public Optional<byte[]> keyCopy(String masterKeyId) {
    return keyring.keys().stream().filter(key -> key.id().equals(masterKeyId) && key.hasKeyBytes()).findFirst()
      .map(MasterKey::keyCopy);
  }
}
