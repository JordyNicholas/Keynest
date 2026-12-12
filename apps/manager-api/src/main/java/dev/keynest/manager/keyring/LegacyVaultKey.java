package dev.keynest.manager.keyring;

import java.util.Arrays;
import java.util.Objects;

/**
 * The server-wide vault key that items are written and read with until per-user data keys exist (ADR-0026 §4). With the
 * keyring on it is the keyring's legacy entry; with the keyring off it is {@code keynest.vault.key-hex}.
 */
public final class LegacyVaultKey {

  private final String keyId;
  private final byte[] key;

  LegacyVaultKey(String keyId, byte[] key) {
    this.keyId = Objects.requireNonNull(keyId, "keyId");
    if (key.length != MasterKey.KEY_LENGTH)
      throw new IllegalArgumentException("vault key must be 32 bytes");
    this.key = key.clone();
  }

  public String keyId() {
    return keyId;
  }

  /** A fresh copy of the key bytes, which the caller owns and may clear. */
  public byte[] keyCopy() {
    return key.clone();
  }

  /** Clears the held bytes at shutdown, on a best-effort basis. */
  void destroy() {
    Arrays.fill(key, (byte) 0);
  }

  @Override
  public String toString() {
    return "LegacyVaultKey[" + keyId + "]";
  }
}
