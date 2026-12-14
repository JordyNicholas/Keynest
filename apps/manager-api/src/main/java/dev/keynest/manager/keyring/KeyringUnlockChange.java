package dev.keynest.manager.keyring;

import dev.keynest.manager.state.StateDirectory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Objects;

/**
 * ADR-0026 §2, changing the unlock secret or switching the keyring file's mode: the code action
 * {@code keynest.keyring.unlock-change}, whose scope is the target mode.
 *
 * <ul>
 * <li>The target is {@code passphrase} when {@code KEYNEST_KEYRING_NEW_UNLOCK_FILE} is set (locking a plain file, or a
 * new secret for a locked one), and {@code none} otherwise (unlocking).</li>
 * <li>Both starts read the keyring with the current setting. The request start writes the code to
 * {@code keyring/codes/unlock-change.code} and stops.</li>
 * <li>The start with the code rewrites the file atomically in the target mode, with a new salt and a new epoch, checks
 * that it opens with the target setting, and stops: the next start needs the new settings. The old epoch makes every
 * earlier code stop working, and older state directory backups stay in the old mode under the old secret.</li>
 * </ul>
 *
 * Codes and secrets never appear in the log or in a message.
 */
final class KeyringUnlockChange {

  private static final Logger LOG = LoggerFactory.getLogger(KeyringUnlockChange.class);
  private static final String SETTING = "keynest.keyring.unlock-change";

  /** A start that changed the keyring file's mode or secret stops with this; it names settings, never values. */
  static final class Changed extends IllegalStateException {
    Changed(String message) {
      super(message);
    }
  }

  private final KeyringCodeFiles codes;
  private final SecureRandom random;
  private final Path file;
  private final StateDirectory directory;

  KeyringUnlockChange(StateDirectory directory, Path file, SecureRandom random) {
    this.directory = Objects.requireNonNull(directory, "directory");
    this.file = Objects.requireNonNull(file, "file");
    this.random = Objects.requireNonNull(random, "random");
    this.codes = new KeyringCodeFiles(directory);
  }

  /**
   * Runs the action for {@code value} ({@code request} or a code) on {@code keyring}, read with {@code current}, towards
   * {@code target}. It always stops the start: {@link KeyringOperations.CodeIssued} after a request, {@link Changed}
   * after the change. {@code keyring} and both codecs stay the caller's.
   */
  void run(KeyringFile keyring, KeyringFileCodec current, String value, KeyringFileCodec target) {
    Objects.requireNonNull(keyring, "keyring");
    Objects.requireNonNull(current, "current");
    Objects.requireNonNull(target, "target");
    String setting = Objects.requireNonNull(value, "value").strip();
    if (current.mode() == KeyringFileCodec.Mode.NONE && target.mode() == KeyringFileCodec.Mode.NONE)
      throw new IllegalStateException(SETTING + " refused: the keyring file is already in the default mode; set "
        + "KEYNEST_KEYRING_NEW_UNLOCK_FILE to lock it with an unlock secret");
    String scope = target.mode().id();
    String code = code(keyring, scope);
    if (KeyringCodes.REQUEST.equalsIgnoreCase(setting)) {
      Path path = codes.issue(KeyringCodes.Action.UNLOCK_CHANGE, scope, keyring.epoch(), keyring.counter(), code);
      LOG.warn("Keyring one-time code for {} ({}) issued: read it from {}.", KeyringCodes.Action.UNLOCK_CHANGE.id(),
        scope, path);
      throw new KeyringOperations.CodeIssued(
        "keyring: the one-time code for " + SETTING + " to the " + describe(target) + " was written to " + path
          + ". Start Keynest again with " + SETTING + " set to that code and the same unlock " + "settings.");
    }
    if (!KeyringCodes.matches(code, setting))
      throw new IllegalStateException(SETTING + " refused: the code does not match. A code works once, for the target "
        + "mode it was issued for, and only until the next keyring operation; remove the setting, or start with "
        + SETTING + "=request for a new code");
    KeyringFile changed = keyring.unlockChanged(random);
    try {
      KeyringBootstrap.write(directory, file, changed, target);
      verify(changed, target);
      codes.remove(KeyringCodes.Action.UNLOCK_CHANGE);
      codes.removeStale(changed.epoch(), changed.counter());
    } finally {
      changed.destroy();
    }
    LOG.warn(
      "Keyring file rewritten in the {}, with a new epoch: every earlier keyring code stops working. Older "
        + "backups of the Keynest state directory stay in the old mode{}.",
      describe(target), current.mode() == KeyringFileCodec.Mode.PASSPHRASE ? ", under the old unlock secret" : "");
    throw new Changed("keyring: the keyring file is now in the " + describe(target) + ". Remove " + SETTING + " and "
      + "KEYNEST_KEYRING_NEW_UNLOCK_FILE, " + nextSettings(target)
      + ", back up the Keynest state directory, then start " + "Keynest again.");
  }

  /** Reads the file back with the target codec, so a secret that cannot open it is never reported as a success. */
  private void verify(KeyringFile written, KeyringFileCodec target) {
    byte[] bytes = directory.read(file, KeyringBackupFile.MAX_FILE_BYTES);
    KeyringFile check = null;
    try {
      if (bytes == null)
        throw new IllegalStateException(SETTING + " refused: the keyring file did not read back");
      check = target.decode(bytes);
      byte[] left = check.encode();
      byte[] right = written.encode();
      try {
        if (!Arrays.equals(left, right))
          throw new IllegalStateException(SETTING + " refused: the keyring file did not read back unchanged");
      } finally {
        Arrays.fill(left, (byte) 0);
        Arrays.fill(right, (byte) 0);
      }
    } finally {
      if (bytes != null)
        Arrays.fill(bytes, (byte) 0);
      if (check != null)
        check.destroy();
    }
  }

  private static String describe(KeyringFileCodec target) {
    return target.mode() == KeyringFileCodec.Mode.NONE ? "default mode" : "unlock mode";
  }

  private static String nextSettings(KeyringFileCodec target) {
    return target.mode() == KeyringFileCodec.Mode.NONE
      ? "set keynest.keyring.unlock=none and remove KEYNEST_KEYRING_UNLOCK_FILE"
      : "set keynest.keyring.unlock=passphrase with KEYNEST_KEYRING_UNLOCK_FILE naming the new secret's file";
  }

  private static String code(KeyringFile keyring, String scope) {
    byte[] key = keyring.active().keyCopy();
    try {
      return KeyringCodes.compute(key, KeyringCodes.Action.UNLOCK_CHANGE, scope, keyring.epoch(), keyring.counter());
    } finally {
      Arrays.fill(key, (byte) 0);
    }
  }
}
