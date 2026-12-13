package dev.keynest.manager.anchor;

import java.util.Map;
import java.util.UUID;

/**
 * Re-signs the anchor logs a running process holds after a master key rotation (ADR-0025 §2, ADR-0026 §3 step 3). The
 * keyring calls it once the rotated keyring is in use; the anchor rewrites each log from the state it holds, so it
 * stays the one writer of its logs.
 */
public interface AnchorResigning {

  /** Re-signs every log that names another master key than the active one. Never throws for a single log. */
  AnchorLog.Resigned resign();

  /**
   * The master key each log names ({@link AnchorLog#namedKeys}), read while no write appends to a log. Throws when a
   * log cannot be read, or when writes keep the logs busy, so that the keyring keeps every key in use.
   */
  Map<UUID, String> namedKeys();
}
