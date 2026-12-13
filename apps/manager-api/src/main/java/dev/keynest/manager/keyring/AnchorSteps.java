package dev.keynest.manager.keyring;

import dev.keynest.manager.anchor.AnchorLog;
import dev.keynest.manager.anchor.AnchorResigning;
import dev.keynest.manager.state.StateDirectory;

import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Supplier;

/**
 * ADR-0026's steps for the rollback anchor (ADR-0025 §2): re-signing the anchor logs under the active master key after
 * a rotation (§3 step 3), and the master keys logs name, which the check before retirement keeps in use (§3 step 4).
 * With the anchor off the logs are left alone: a log under a key that later loses its bytes is an unverifiable log when
 * the anchor is turned on again, and re-anchoring rebuilds it (ADR-0025 §4).
 */
interface AnchorSteps {

  /**
   * Re-signs every log that names another master key than {@code keyring}'s active key. A log that cannot be re-signed is
   * counted; one whose first record cannot be read, or that the state directory refuses, throws.
   */
  AnchorLog.Resigned resign(KeyringFile keyring);

  /** The master key IDs anchor logs name, read under {@code keyring}. Throws when a log cannot be read. */
  Set<String> namedKeyIds(KeyringFile keyring);

  /** The anchor is off: no log is re-signed or keeps a key. */
  AnchorSteps OFF = new AnchorSteps() {
    @Override
    public AnchorLog.Resigned resign(KeyringFile keyring) {
      return new AnchorLog.Resigned(0, 0);
    }

    @Override
    public Set<String> namedKeyIds(KeyringFile keyring) {
      return Set.of();
    }
  };

  /** At startup, before the anchor loads its logs: the keyring re-signs the files itself. */
  static AnchorSteps atStartup(StateDirectory directory) {
    Objects.requireNonNull(directory, "directory");
    return new AnchorSteps() {
      @Override
      public AnchorLog.Resigned resign(KeyringFile keyring) {
        return new AnchorLog(directory, new KeyringFileAnchorKeys(keyring)).resignAll();
      }

      @Override
      public Set<String> namedKeyIds(KeyringFile keyring) {
        return named(directory, keyring);
      }
    };
  }

  /**
   * In the running API, where the anchor holds its logs' state: the anchor re-signs them, so it stays their one writer,
   * and reads the keys they name while no write appends to them. {@code anchor} is looked up when a rotation runs.
   */
  static AnchorSteps running(Supplier<AnchorResigning> anchor) {
    Objects.requireNonNull(anchor, "anchor");
    return new AnchorSteps() {
      @Override
      public AnchorLog.Resigned resign(KeyringFile keyring) {
        return anchor.get().resign();
      }

      @Override
      public Set<String> namedKeyIds(KeyringFile keyring) {
        return new TreeSet<>(anchor.get().namedKeys().values());
      }
    };
  }

  private static Set<String> named(StateDirectory directory, KeyringFile keyring) {
    return new TreeSet<>(new AnchorLog(directory, new KeyringFileAnchorKeys(keyring)).namedKeys().values());
  }
}
