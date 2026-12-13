package dev.keynest.manager.keyring;

import dev.keynest.manager.anchor.AnchorMasterKeys;

import java.util.Objects;
import java.util.Optional;

/**
 * The anchor's view of the keyring (ADR-0025 §2): the active master key's ID, and a copy of the bytes of any master key a
 * log names. Key bytes are copied under the holder's read lock, so a scheduled rotation never clears them mid-copy.
 */
final class KeyringAnchorKeys implements AnchorMasterKeys {

  private final KeyringHolder holder;

  KeyringAnchorKeys(KeyringHolder holder) {
    this.holder = Objects.requireNonNull(holder, "holder");
  }

  @Override
  public String activeKeyId() {
    return holder.current().active().id();
  }

  @Override
  public Optional<byte[]> keyCopy(String masterKeyId) {
    return holder.read(keyring -> keyring.keys().stream()
      .filter(key -> key.id().equals(masterKeyId) && key.hasKeyBytes()).findFirst().map(MasterKey::keyCopy));
  }
}
