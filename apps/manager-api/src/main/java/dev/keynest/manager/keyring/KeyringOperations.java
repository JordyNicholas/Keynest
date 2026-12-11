package dev.keynest.manager.keyring;

import dev.keynest.manager.state.StateDirectory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * The keyring work done at startup, after the keyring file is opened (ADR-0026 §3).
 *
 * <ol>
 * <li>Code files made for another epoch or operation counter are deleted.</li>
 * <li>Housekeeping: data keys not wrapped under the active master key are re-wrapped; once the check before retirement
 * passes, retiring master keys become retired; a retired key's bytes are removed after the retention period, unless a
 * stored data key still names it.</li>
 * <li>At most one operator action runs: a manual master key rotation ({@code keynest.keyring.rotate}) or a backup
 * confirmation ({@code keynest.keyring.backup-confirmed}). With the value {@code request}, the start writes the action's
 * one-time code to its code file and stops. With a code, the start checks it, performs the action, counts it and
 * deletes the code file. A code left set afterwards no longer matches, and refuses startup.</li>
 * <li>After a rotation, housekeeping runs again, so the new key wraps every data key before the API serves requests.</li>
 * <li>After an action, code files for the counter it moved past are deleted.</li>
 * </ol>
 *
 * <p>
 * Codes never appear in the log or in an exception message: only the action and the code file's path do.
 */
final class KeyringOperations {

  private static final Logger LOG = LoggerFactory.getLogger(KeyringOperations.class);

  /**
   * The operator settings, already checked by the startup validator.
   *
   * @param rotate           {@code keynest.keyring.rotate}: blank, {@code request} or a code
   * @param rotateUnbacked   {@code keynest.keyring.rotate-unbacked}: blank or a code
   * @param backupConfirmed  {@code keynest.keyring.backup-confirmed}: blank, {@code request} or a code
   * @param retiredRetention {@code keynest.keyring.retired-retention}: how long a retired key keeps its bytes
   */
  record Settings(String rotate, String rotateUnbacked, String backupConfirmed, Duration retiredRetention) {

    Settings {
      rotate = blankToEmpty(rotate);
      rotateUnbacked = blankToEmpty(rotateUnbacked);
      backupConfirmed = blankToEmpty(backupConfirmed);
      Objects.requireNonNull(retiredRetention, "retiredRetention");
    }

    private static String blankToEmpty(String value) {
      return value == null ? "" : value.strip();
    }

    /** Names which settings are set, never their values: they may hold one-time codes. */
    @Override
    public String toString() {
      return "Settings[rotate=" + shown(rotate) + ", rotateUnbacked=" + shown(rotateUnbacked) + ", backupConfirmed="
        + shown(backupConfirmed) + ", retiredRetention=" + retiredRetention + "]";
    }

    private static String shown(String value) {
      return value.isEmpty() ? "unset" : KeyringCodes.REQUEST.equalsIgnoreCase(value) ? KeyringCodes.REQUEST : "code";
    }
  }

  /** A start that issued a one-time code stops with this. Its message names the action and the file, never the code. */
  static final class CodeIssued extends IllegalStateException {
    CodeIssued(String message) {
      super(message);
    }
  }

  /** ADR-0026 §3: the owner-confirmed default retention of retired master keys. */
  static final Duration DEFAULT_RETENTION = Duration.ofDays(365);

  private final StateDirectory directory;
  private final Path file;
  private final KeyringCodeFiles codes;
  private final MasterKeySweep sweep;
  private final SecureRandom random;
  private final Clock clock;

  KeyringOperations(StateDirectory directory, Path file, MasterKeySweep sweep, SecureRandom random, Clock clock) {
    this.directory = Objects.requireNonNull(directory, "directory");
    this.file = Objects.requireNonNull(file, "file");
    this.codes = new KeyringCodeFiles(directory);
    this.sweep = Objects.requireNonNull(sweep, "sweep");
    this.random = Objects.requireNonNull(random, "random");
    this.clock = Objects.requireNonNull(clock, "clock");
  }

  /**
   * Runs the startup work and returns the keyring to use. {@code keyring} is destroyed when it is replaced, and also when
   * this method throws.
   */
  KeyringFile run(KeyringFile keyring, Settings settings) {
    KeyringFile current = keyring;
    try {
      int stale = codes.removeStale(current.epoch(), current.counter());
      if (stale > 0)
        LOG.info("Deleted {} keyring code files made before the last keyring operation; their codes no longer work.",
          stale);
      if (settings.retiredRetention().compareTo(DEFAULT_RETENTION) < 0)
        LOG.warn(
          "keynest.keyring.retired-retention is {}, shorter than the default of 365 days: a database backup "
            + "older than that can be restored only with the Keynest state directory backup of its own time.",
          settings.retiredRetention());
      current = housekeeping(current, settings.retiredRetention());
      long counter = current.counter();
      if (!settings.rotate().isEmpty())
        current = rotate(current, settings);
      else if (!settings.backupConfirmed().isEmpty())
        current = confirmBackup(current, settings.backupConfirmed());
      // Codes issued for the counter this action moved past no longer work: they do not stay on disk.
      if (current.counter() != counter)
        codes.removeStale(current.epoch(), current.counter());
      return current;
    } catch (RuntimeException e) {
      current.destroy();
      throw e;
    }
  }

  private KeyringFile rotate(KeyringFile keyring, Settings settings) {
    if (keyring.keys().size() >= KeyringFile.MAX_KEYS)
      throw new IllegalStateException("keynest.keyring.rotate refused: the keyring file already holds "
        + KeyringFile.MAX_KEYS + " master keys, the most it can, so it has no room for the next pending key");
    boolean unbacked = !keyring.pendingKeyBackedUp();
    if (KeyringCodes.REQUEST.equalsIgnoreCase(settings.rotate())) {
      Path rotateFile = issue(keyring, KeyringCodes.Action.ROTATE);
      if (!unbacked) {
        codes.remove(KeyringCodes.Action.ROTATE_UNBACKED);
        throw new CodeIssued("keyring: the one-time code for keynest.keyring.rotate was written to " + rotateFile
          + ". Start Keynest again with keynest.keyring.rotate set to that code.");
      }
      Path unbackedFile = issue(keyring, KeyringCodes.Action.ROTATE_UNBACKED);
      LOG.warn("No confirmed backup of the Keynest state directory holds the master key this rotation activates.");
      throw new CodeIssued("keyring: the one-time code for keynest.keyring.rotate was written to " + rotateFile
        + ". No confirmed backup of the Keynest state directory holds the master key this rotation activates: back "
        + "the directory up and confirm it with keynest.keyring.backup-confirmed=request, then request a new rotation "
        + "code; or rotate anyway by also setting keynest.keyring.rotate-unbacked to the code written to "
        + unbackedFile + ".");
    }
    if (!matches(keyring, KeyringCodes.Action.ROTATE, settings.rotate()))
      throw refused("keynest.keyring.rotate");
    if (unbacked) {
      if (settings.rotateUnbacked().isEmpty())
        throw new IllegalStateException("keynest.keyring.rotate refused: no confirmed backup of the Keynest state "
          + "directory holds the master key this rotation activates; set keynest.keyring.rotate-unbacked to the code in "
          + codes.file(KeyringCodes.Action.ROTATE_UNBACKED) + ", or confirm a backup and request a new code");
      if (!matches(keyring, KeyringCodes.Action.ROTATE_UNBACKED, settings.rotateUnbacked()))
        throw refused("keynest.keyring.rotate-unbacked");
    } else if (!settings.rotateUnbacked().isEmpty()) {
      throw new IllegalStateException("keynest.keyring.rotate-unbacked refused: a confirmed backup holds the master "
        + "key this rotation activates, so it is not needed; remove the setting");
    }
    Instant now = clock.instant();
    KeyringFile rotated = keyring.rotated(random, now);
    replace(keyring, rotated);
    codes.remove(KeyringCodes.Action.ROTATE);
    codes.remove(KeyringCodes.Action.ROTATE_UNBACKED);
    LOG.warn(
      "Master key rotated: {} is active and {} is retiring until every data key is re-wrapped under the new key. "
        + "Back up the Keynest state directory now, and confirm it with keynest.keyring.backup-confirmed.",
      rotated.active().id(), keyring.active().id());
    keyring.destroy();
    try {
      return housekeeping(rotated, null);
    } catch (RuntimeException e) {
      rotated.destroy();
      throw e;
    }
  }

  private KeyringFile confirmBackup(KeyringFile keyring, String value) {
    if (KeyringCodes.REQUEST.equalsIgnoreCase(value)) {
      Path path = issue(keyring, KeyringCodes.Action.BACKUP_CONFIRMED);
      throw new CodeIssued("keyring: the one-time code for keynest.keyring.backup-confirmed was written to " + path
        + ". Back up the Keynest state directory first, then start Keynest again with "
        + "keynest.keyring.backup-confirmed set to that code.");
    }
    if (!matches(keyring, KeyringCodes.Action.BACKUP_CONFIRMED, value))
      throw refused("keynest.keyring.backup-confirmed");
    Instant now = clock.instant();
    KeyringFile confirmed = keyring.backupConfirmed(now);
    replace(keyring, confirmed);
    codes.remove(KeyringCodes.Action.BACKUP_CONFIRMED);
    LOG.info("Backup of the Keynest state directory confirmed; the keyring records it at {}.", now);
    keyring.destroy();
    return confirmed;
  }

  /**
   * Re-wraps data keys, retires keys once the check before retirement passes, and removes retired key bytes after the
   * retention period. {@code retention} is {@code null} right after a rotation, which removes nothing.
   */
  private KeyringFile housekeeping(KeyringFile keyring, Duration retention) {
    Instant now = clock.instant();
    MasterKeySweep.Result result = sweep.run(keyring, now);
    if (result.rewrapped() > 0)
      LOG.info("Re-wrapped {} data keys under the active master key {}.", result.rewrapped(), keyring.active().id());
    if (result.failed() > 0)
      LOG.warn("{} data keys could not be re-wrapped under the active master key; older master keys stay in use "
        + "until they are.", result.failed());
    if (result.unreadable() > 0)
      LOG.warn("{} data keys name the active master key but do not unwrap with it; older master keys stay in use until "
        + "they are restored from a matching database backup.", result.unreadable());
    int retired = 0;
    int reopened = 0;
    int removed = 0;
    List<MasterKey> next = new ArrayList<>(keyring.keys().size());
    for (MasterKey key : keyring.keys()) {
      MasterKey copy;
      if (key.state() == MasterKeyState.RETIRING && result.verified()) {
        copy = key.inState(MasterKeyState.RETIRED, now);
        retired++;
      } else if (key.state() == MasterKeyState.RETIRED && key.hasKeyBytes()
        && result.referencedKeyIds().contains(key.id())) {
        // ADR-0026 §3: a retired key that stored data keys still name (a restored database) is retiring again.
        copy = key.inState(MasterKeyState.RETIRING, now);
        reopened++;
      } else if (retention != null && key.state() == MasterKeyState.RETIRED && key.hasKeyBytes()
        && KeyringKeyIds.isMasterKeyId(key.id()) && !result.referencedKeyIds().contains(key.id())
        && !key.since().plus(retention).isAfter(now)) {
        // Only keyring master keys (mk:) lose their bytes here: they wrap data keys alone, so the rows above are every
        // reference. A retired legacy key may still seal items; its removal is a later ADR-0026 step.
        copy = key.withoutKeyBytes();
        removed++;
      } else {
        copy = key.inState(key.state(), key.since());
      }
      next.add(copy);
    }
    if (retired + reopened + removed == 0) {
      next.forEach(MasterKey::destroy);
      return keyring;
    }
    KeyringFile changed = keyring.withKeys(next);
    replace(keyring, changed);
    if (retired > 0)
      LOG.info("{} master keys retired: every data key is wrapped under the active key and unwraps with it.", retired);
    if (reopened > 0)
      LOG.warn("{} retired master keys are retiring again: stored data keys still name them.", reopened);
    if (removed > 0)
      LOG.info("Removed the key bytes of {} retired master keys after the retention period; their IDs stay in the "
        + "keyring file.", removed);
    keyring.destroy();
    return changed;
  }

  /** Writes {@code next}; on failure it is destroyed and {@code current} stays the caller's to destroy. */
  private void replace(KeyringFile current, KeyringFile next) {
    try {
      KeyringBootstrap.write(directory, file, next);
    } catch (RuntimeException e) {
      next.destroy();
      throw e;
    }
  }

  private Path issue(KeyringFile keyring, KeyringCodes.Action action) {
    String code = code(keyring, action);
    Path path = codes.issue(action, KeyringCodes.ALL, keyring.epoch(), keyring.counter(), code);
    LOG.warn("Keyring one-time code for {} issued: read it from {}.", action.id(), path);
    return path;
  }

  private static boolean matches(KeyringFile keyring, KeyringCodes.Action action, String candidate) {
    return KeyringCodes.matches(code(keyring, action), candidate);
  }

  private static String code(KeyringFile keyring, KeyringCodes.Action action) {
    byte[] key = keyring.active().keyCopy();
    try {
      return KeyringCodes.compute(key, action, KeyringCodes.ALL, keyring.epoch(), keyring.counter());
    } finally {
      Arrays.fill(key, (byte) 0);
    }
  }

  private static IllegalStateException refused(String setting) {
    return new IllegalStateException(setting + " refused: the code does not match. A code works once, and only until "
      + "the next keyring operation; remove the setting, or start with " + setting + "=request for a new code");
  }
}
