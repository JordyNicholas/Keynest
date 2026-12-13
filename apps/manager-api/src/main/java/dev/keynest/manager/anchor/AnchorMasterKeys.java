package dev.keynest.manager.anchor;

import java.util.Optional;

/**
 * The master keys anchor keys derive from (ADR-0025 §2): the keyring's active key for new logs, and any key a log
 * names. Kept apart from the keyring classes so the anchor reads key bytes only through this interface.
 */
public interface AnchorMasterKeys {

  /** The ID of the keyring's active master key. */
  String activeKeyId();

  /**
   * A fresh copy of the bytes of the master key with this ID, which the caller clears; empty when the keyring lacks the
   * key or its bytes.
   */
  Optional<byte[]> keyCopy(String masterKeyId);
}
