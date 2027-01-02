package dev.keynest.manager.keyring;

import dev.keynest.manager.anchor.AnchorLog;
import dev.keynest.manager.config.KeyringProperties;
import dev.keynest.manager.state.StateDirectory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * The keyring work done at startup, after the keyring file is opened (ADR-0026 §3).
 *
 * <ol>
 * <li>Code files made for another epoch or operation counter are deleted.</li>
 * <li>Housekeeping: with the rollback anchor on, its logs are re-signed under the active master key; data keys not
 * wrapped under the active master key are re-wrapped; once the check before retirement passes and no anchor log names
 * them, retiring master keys become retired; a retired key's bytes are removed after the retention period, unless a
 * stored data key or an anchor log still names it.</li>
 * <li>At most one operator action runs: a manual master key rotation ({@code keynest.keyring.rotate}), a backup
 * confirmation ({@code keynest.keyring.backup-confirmed}), a data key rotation ({@code keynest.keyring.rotate-data-keys}
 * for {@code keynest.keyring.scope}) or the compromise procedure ({@code keynest.keyring.compromise}). With the value {@code request}, the start writes the action's
 * one-time code to its code file and stops. With a code, the start checks it, performs the action, counts it and
 * deletes the code file. A code left set afterwards no longer matches, and refuses startup.</li>
 * <li>After a rotation or the compromise procedure, housekeeping runs again, so the new key wraps every data key before the API serves requests.</li>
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
   * @param rotateDataKeys   {@code keynest.keyring.rotate-data-keys}: blank, {@code request} or a code
   * @param scope            {@code keynest.keyring.scope}, normalized: {@code all} or a user ID in lower case
   * @param compromise       {@code keynest.keyring.compromise}: blank, {@code request} or a code
   * @param retiredRetention {@code keynest.keyring.retired-retention}: how long a retired key keeps its bytes
   */
  record Settings(String rotate, String rotateUnbacked, String backupConfirmed, String rotateDataKeys, String scope,
    String compromise, Duration retiredRetention) {

    Settings {
      rotate = blankToEmpty(rotate);
      rotateUnbacked = blankToEmpty(rotateUnbacked);
      backupConfirmed = blankToEmpty(backupConfirmed);
      rotateDataKeys = blankToEmpty(rotateDataKeys);
      compromise = blankToEmpty(compromise);
      scope = KeyringProperties.normalizedScope(scope);
      if (scope == null)
        throw new IllegalArgumentException("keynest.keyring.scope must be all or a user ID");
      Objects.requireNonNull(retiredRetention, "retiredRetention");
    }

    /** No data key rotation. */
    Settings(String rotate, String rotateUnbacked, String backupConfirmed, Duration retiredRetention) {
      this(rotate, rotateUnbacked, backupConfirmed, "", KeyringCodes.ALL, "", retiredRetention);
    }

    private static String blankToEmpty(String value) {
      return value == null ? "" : value.strip();
    }

    /** Names which settings are set, never their values: they may hold one-time codes. */
    @Override
    public String toString() {
      return "Settings[rotate=" + shown(rotate) + ", rotateUnbacked=" + shown(rotateUnbacked) + ", backupConfirmed="
        + shown(backupConfirmed) + ", rotateDataKeys=" + shown(rotateDataKeys) + ", scope=" + scope + ", compromise="
        + shown(compromise) + ", retiredRetention=" + retiredRetention + "]";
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

  /** Writes a changed keyring: at startup straight into the file, in the running API through its holder. */
  @FunctionalInterface
  interface Installer {
    /** Writes {@code next}; when this throws, nothing changed and {@code next} stays the caller's. */
    void install(KeyringFile next);
  }

  /** What a scheduled rotation did (ADR-0026 §3). */
  enum ScheduledOutcome {
    /** The pending key is active and the data keys are re-wrapped under it. */
    ROTATED,
    /** Skipped: no confirmed backup of the state directory holds the pending key (the backup gate). */
    NO_CONFIRMED_BACKUP,
    /** Skipped: the keyring file has no room for the next pending key. */
    KEYRING_FULL
  }

  /**
   * The outcome of a scheduled rotation and the keyring to use afterwards: the one passed in when the rotation was
   * skipped, otherwise the newly written one.
   */
  record Scheduled(KeyringFile keyring, ScheduledOutcome outcome) {
  }

  private final StateDirectory directory;
  private final Path file;
  private final KeyringFileCodec codec;
  /** The installer passed in, or {@code null} for writing straight into the file with {@link #codec}. */
  private final Installer explicitInstaller;
  private final Installer installer;
  private final KeyringCodeFiles codes;
  private final MasterKeySweep sweep;
  private final DataKeyRotation dataKeys;
  private final SecureRandom random;
  private final Clock clock;
  private final AnchorSteps anchors;

  /**
   * The data key table operations a data key rotation by code needs. {@code count} and {@code retire} take the
   * normalized scope; {@code retire} runs in its own transaction.
   */
  interface DataKeyRotation {
    long count(String scope);

    int retire(String scope, Instant now);

    /**
     * ADR-0026 §3 with ADR-0041 §3, the compromise procedure: retires every active data key and, in the same transaction,
     * deletes every saved AI provider key, because moving a key that may have leaked would only make it look safe, and
     * every run token (ADR-0043 §5).
     */
    Compromised compromise(Instant now);

    /** What the compromise procedure did to the tables. */
    record Compromised(int retiredDataKeys, int deletedAiKeys, int deletedRunTokens, int deletedHelpers) {
    }

    /** Over {@code user_data_keys} through {@code jdbc}, one transaction for the retirement. */
    static DataKeyRotation of(UserDataKeyStore store, TransactionTemplate transactions) {
      return new DataKeyRotation() {
        @Override
        public long count(String scope) {
          return store.countActive(scope);
        }

        @Override
        public int retire(String scope, Instant now) {
          Integer retired = transactions.execute(status -> store.retireActive(scope, now));
          return retired == null ? 0 : retired;
        }

        @Override
        public Compromised compromise(Instant now) {
          return transactions.execute(status -> new Compromised(store.retireActive(KeyringCodes.ALL, now),
            store.deleteSavedAiKeys(), store.deleteRunTokens(), store.deleteAgentHelpers()));
        }
      };
    }
  }

  /** Without a data key table: a data key rotation by code is refused. */
  KeyringOperations(StateDirectory directory, Path file, MasterKeySweep sweep, SecureRandom random, Clock clock) {
    this(directory, file, sweep, null, random, clock);
  }

  KeyringOperations(StateDirectory directory, Path file, MasterKeySweep sweep, DataKeyRotation dataKeys,
    SecureRandom random, Clock clock) {
    this(directory, file, null, sweep, dataKeys, random, clock);
  }

  /**
   * For the running API: every changed keyring is written into the file and swapped in through {@code holder}, so a
   * scheduled rotation never clears a keyring while a request uses it. Code actions do not run here.
   */
  static KeyringOperations running(StateDirectory directory, Path file, KeyringHolder holder, MasterKeySweep sweep,
    SecureRandom random, Clock clock) {
    return running(directory, file, KeyringFileCodec.plain(), holder, sweep, random, clock);
  }

  /** As above, writing the keyring file in {@code codec}'s mode (ADR-0026 §2, unlock at startup). */
  static KeyringOperations running(StateDirectory directory, Path file, KeyringFileCodec codec, KeyringHolder holder,
    MasterKeySweep sweep, SecureRandom random, Clock clock) {
    Objects.requireNonNull(holder, "holder");
    Objects.requireNonNull(codec, "codec");
    return new KeyringOperations(directory, file,
      next -> holder.install(next, keyring -> KeyringBootstrap.write(directory, file, keyring, codec)), sweep, null,
      random, clock);
  }

  private KeyringOperations(StateDirectory directory, Path file, Installer installer, MasterKeySweep sweep,
    DataKeyRotation dataKeys, SecureRandom random, Clock clock) {
    this(directory, file, installer, sweep, dataKeys, random, clock, AnchorSteps.OFF, KeyringFileCodec.plain());
  }

  private KeyringOperations(StateDirectory directory, Path file, Installer installer, MasterKeySweep sweep,
    DataKeyRotation dataKeys, SecureRandom random, Clock clock, AnchorSteps anchors, KeyringFileCodec codec) {
    this.directory = Objects.requireNonNull(directory, "directory");
    this.file = Objects.requireNonNull(file, "file");
    this.codec = Objects.requireNonNull(codec, "codec");
    this.explicitInstaller = installer;
    this.installer = installer != null
      ? installer
      : next -> KeyringBootstrap.write(this.directory, this.file, next, this.codec);
    this.codes = new KeyringCodeFiles(directory);
    this.sweep = Objects.requireNonNull(sweep, "sweep");
    this.dataKeys = dataKeys;
    this.random = Objects.requireNonNull(random, "random");
    this.clock = Objects.requireNonNull(clock, "clock");
    this.anchors = Objects.requireNonNull(anchors, "anchors");
  }

  /**
   * These operations with the rollback anchor's steps (ADR-0026 §3 steps 3 and 4): housekeeping re-signs the anchor logs
   * under the active master key, and a key that a log still names is neither retired nor stripped of its bytes.
   */
  KeyringOperations withAnchor(AnchorSteps steps) {
    return new KeyringOperations(directory, file, explicitInstaller, sweep, dataKeys, random, clock, steps, codec);
  }

  /**
   * These operations writing the keyring file at startup in {@code codec}'s mode (ADR-0026 §2, unlock at startup). The
   * running API's operations take their codec in {@link #running}.
   */
  KeyringOperations withCodec(KeyringFileCodec codec) {
    return new KeyringOperations(directory, file, explicitInstaller, sweep, dataKeys, random, clock, anchors, codec);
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
      else if (!settings.rotateDataKeys().isEmpty())
        current = rotateDataKeys(current, settings.rotateDataKeys(), settings.scope());
      else if (!settings.compromise().isEmpty())
        current = compromise(current, settings.compromise());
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

  /**
   * ADR-0026 §3, scheduled rotation, in the running API. It runs only behind the backup gate: when no confirmed backup
   * of the state directory holds the pending key, the run is skipped with a warning, and every later run warns again
   * until a backup is confirmed. Otherwise it activates the pending key as a manual rotation does, deletes the code files
   * the counter moved past and re-wraps every data key under the new key; the old key retires once the check before
   * retirement passes.
   *
   * <p>
   * {@code keyring} is the current keyring. It is destroyed once the rotated keyring replaced it; when the run is
   * skipped, or the rotated keyring could not be written, it stays in use and is returned. A re-wrap that fails after the
   * rotation keeps the old key retiring, and the next start or rotation finishes it.
   */
  Scheduled rotateOnSchedule(KeyringFile keyring) {
    if (keyring.keys().size() >= KeyringFile.MAX_KEYS) {
      LOG.warn("Scheduled master key rotation skipped: the keyring file already holds {} master keys, the most it can, "
        + "so it has no room for the next pending key.", KeyringFile.MAX_KEYS);
      return new Scheduled(keyring, ScheduledOutcome.KEYRING_FULL);
    }
    if (!keyring.pendingKeyBackedUp()) {
      LOG.warn("Scheduled master key rotation skipped: no confirmed backup of the Keynest state directory holds the "
        + "master key it would activate. Back the directory up and confirm it with "
        + "keynest.keyring.backup-confirmed; until then every scheduled run is skipped.");
      return new Scheduled(keyring, ScheduledOutcome.NO_CONFIRMED_BACKUP);
    }
    KeyringFile rotated = keyring.rotated(random, clock.instant());
    replace(keyring, rotated);
    LOG.warn("Master key rotated on schedule: {} is active and {} is retiring until every data key is re-wrapped under "
      + "the new key. Back up the Keynest state directory now, and confirm it with keynest.keyring.backup-confirmed; "
      + "the next scheduled rotation waits for that confirmation.", rotated.active().id(), keyring.active().id());
    keyring.destroy();
    try {
      int stale = codes.removeStale(rotated.epoch(), rotated.counter());
      if (stale > 0)
        LOG.info("Deleted {} keyring code files made before this rotation; their codes no longer work.", stale);
    } catch (RuntimeException e) {
      // The codes no longer work either way: they are bound to the old counter. Never log the exception: it names paths.
      LOG.warn("Could not delete the keyring code files made before this rotation; their codes no longer work, and the "
        + "next start deletes the files.");
    }
    try {
      return new Scheduled(housekeeping(rotated, null), ScheduledOutcome.ROTATED);
    } catch (RuntimeException e) {
      // The rotated keyring is written and in use: it must not be cleared. Never log the exception: it may name rows.
      LOG.warn(
        "Re-wrapping data keys after the scheduled rotation did not finish; the retiring master key stays in use, "
          + "and the next start finishes the re-wrap.");
      return new Scheduled(rotated, ScheduledOutcome.ROTATED);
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
   * ADR-0026 §3, data key rotation by code: every active data key in {@code scope} becomes {@code retiring}, so each
   * user's next write creates a new active key, and the background reseal moves the user's items to it. The data key
   * table changes first: if writing the keyring file then fails, the code still works and a second start retires only
   * what became active since, which is harmless.
   */
  private KeyringFile rotateDataKeys(KeyringFile keyring, String value, String scope) {
    if (dataKeys == null)
      throw new IllegalStateException("keynest.keyring.rotate-data-keys refused: no data key table");
    boolean all = KeyringCodes.ALL.equals(scope);
    if (KeyringCodes.REQUEST.equalsIgnoreCase(value)) {
      if (dataKeys.count(scope) == 0)
        throw new IllegalStateException("keynest.keyring.rotate-data-keys refused: "
          + (all ? "no user has an" : "user " + scope + " has no") + " active data key to rotate");
      String code = code(keyring, KeyringCodes.Action.ROTATE_DATA_KEYS, scope);
      Path path = codes.issue(KeyringCodes.Action.ROTATE_DATA_KEYS, scope, keyring.epoch(), keyring.counter(), code);
      LOG.warn("Keyring one-time code for {} ({}) issued: read it from {}.", KeyringCodes.Action.ROTATE_DATA_KEYS.id(),
        scope, path);
      throw new CodeIssued("keyring: the one-time code for keynest.keyring.rotate-data-keys with keynest.keyring.scope="
        + scope + " was written to " + path + ". Start Keynest again with keynest.keyring.rotate-data-keys set to that "
        + "code and the same scope.");
    }
    if (!KeyringCodes.matches(code(keyring, KeyringCodes.Action.ROTATE_DATA_KEYS, scope), value))
      throw new IllegalStateException("keynest.keyring.rotate-data-keys refused: the code does not match. A code works "
        + "once, for the scope it was issued for, and only until the next keyring operation; remove the setting, or "
        + "start with keynest.keyring.rotate-data-keys=request for a new code");
    Instant now = clock.instant();
    int retired = dataKeys.retire(scope, now);
    KeyringFile counted = keyring.counted();
    replace(keyring, counted);
    codes.remove(KeyringCodes.Action.ROTATE_DATA_KEYS);
    LOG.warn(
      "Data keys rotated for {}: {} active data keys are retiring. New writes use new data keys, and the "
        + "background reseal moves the stored items to them; a retiring key is deleted once no item uses it.",
      all ? "every user" : "user " + scope, retired);
    keyring.destroy();
    return counted;
  }

  /**
   * ADR-0026 §3, the compromise procedure, the response to a suspected leak of a master key or of the keyring file. It
   * skips the backup gate and never reuses the pending key: every active data key is retired, so each user's next write
   * creates a new one and the background reseal moves the items; every master key in use is replaced by fresh active and
   * pending keys and marked compromised; the data keys are re-wrapped under the new active key; and the marked keys lose
   * their bytes as soon as the check before retirement passes, with no retention period.
   *
   * <p>
   * The data key table changes first: if writing the keyring file then fails, the code still works and a second start
   * retires only what became active since. If the re-wrap does not finish, the marked keys stay retiring with their bytes
   * until a later start finishes it.
   */
  private KeyringFile compromise(KeyringFile keyring, String value) {
    if (dataKeys == null)
      throw new IllegalStateException("keynest.keyring.compromise refused: no data key table");
    if (keyring.keys().size() + 2 > KeyringFile.MAX_KEYS)
      throw new IllegalStateException(
        "keynest.keyring.compromise refused: the keyring file holds " + keyring.keys().size()
          + " master keys and has no room for the two new keys; it holds at most " + KeyringFile.MAX_KEYS);
    if (KeyringCodes.REQUEST.equalsIgnoreCase(value)) {
      Path path = issue(keyring, KeyringCodes.Action.COMPROMISE);
      throw new CodeIssued("keyring: the one-time code for keynest.keyring.compromise was written to " + path
        + ". Start Keynest again with keynest.keyring.compromise set to that code. It replaces every master key and "
        + "data key in use and removes the old master keys from the keyring file once nothing needs them.");
    }
    if (!matches(keyring, KeyringCodes.Action.COMPROMISE, value))
      throw refused("keynest.keyring.compromise");
    Instant now = clock.instant();
    DataKeyRotation.Compromised tables = dataKeys.compromise(now);
    // Before the keyring file changes: if that fails, a retry finds no saved key left to count.
    if (tables.deletedAiKeys() > 0)
      LOG.warn("Compromise procedure: {} saved AI provider keys deleted. Tell their owners to revoke those keys at the "
        + "provider; they can save new ones afterwards.", tables.deletedAiKeys());
    if (tables.deletedRunTokens() > 0)
      LOG.warn("Compromise procedure: {} run tokens deleted. Their owners can make new ones; the secrets those tokens "
        + "covered may have been read, as every item may.", tables.deletedRunTokens());
    if (tables.deletedHelpers() > 0)
      LOG
        .warn("Compromise procedure: {} agent run helpers deleted, with their tasks and every permission to ask. Their "
          + "owners can set them up again.", tables.deletedHelpers());
    KeyringFile replaced = keyring.afterCompromise(random, now);
    replace(keyring, replaced);
    try {
      codes.remove(KeyringCodes.Action.COMPROMISE);
    } catch (RuntimeException e) {
      replaced.destroy();
      throw e;
    }
    long marked = replaced.keys().stream().filter(MasterKey::compromised).count();
    LOG.warn("Compromise procedure: {} is the new active master key; {} master keys are marked compromised and lose "
      + "their bytes as soon as every data key is re-wrapped under the new key; {} active data keys are retiring, and "
      + "the background reseal moves the stored items to new data keys. Back up the Keynest state directory now, and "
      + "confirm it with keynest.keyring.backup-confirmed.", replaced.active().id(), marked, tables.retiredDataKeys());
    long retiredWithBytes = replaced.keys().stream()
      .filter(
        key -> key.state() == MasterKeyState.RETIRED && key.hasKeyBytes() && KeyringKeyIds.isMasterKeyId(key.id()))
      .count();
    if (retiredWithBytes > 0)
      LOG.warn("{} retired master keys keep their bytes for the retention period: the compromise procedure does not "
        + "remove them, so data they protected in older database backups stays exposed.", retiredWithBytes);
    if (replaced.legacy().isPresent())
      LOG.warn("The legacy vault key stays in the keyring: items still sealed under it stay exposed until the "
        + "migration moves them and the legacy floor is raised.");
    keyring.destroy();
    try {
      return housekeeping(replaced, null);
    } catch (RuntimeException e) {
      replaced.destroy();
      throw e;
    }
  }

  /**
   * Re-wraps data keys, retires keys once the check before retirement passes, and removes retired key bytes after the
   * retention period. {@code retention} is {@code null} right after a rotation, which removes nothing after a retention
   * period. A key the compromise procedure marked loses its bytes as soon as it retires, whatever the retention.
   */
  private KeyringFile housekeeping(KeyringFile keyring, Duration retention) {
    Instant now = clock.instant();
    Set<String> anchored = anchorReferences(keyring);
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
    int compromised = 0;
    List<MasterKey> next = new ArrayList<>(keyring.keys().size());
    for (MasterKey key : keyring.keys()) {
      MasterKey copy;
      boolean referenced = result.referencedKeyIds().contains(key.id()) || anchored.contains(key.id());
      if (key.state() == MasterKeyState.RETIRING && result.verified() && !anchored.contains(key.id())
        && key.compromised()) {
        // ADR-0026 §3, compromise procedure: no retention period for a key that may be known to someone else.
        MasterKey retiredKey = key.inState(MasterKeyState.RETIRED, now);
        copy = retiredKey.withoutKeyBytes();
        retiredKey.destroy();
        compromised++;
      } else if (key.state() == MasterKeyState.RETIRING && result.verified() && !anchored.contains(key.id())) {
        copy = key.inState(MasterKeyState.RETIRED, now);
        retired++;
      } else if (key.state() == MasterKeyState.RETIRED && key.hasKeyBytes() && referenced) {
        // ADR-0026 §3: a retired key that stored data keys or anchor logs still name (a restored database or state
        // directory) is retiring again.
        copy = key.inState(MasterKeyState.RETIRING, now);
        reopened++;
      } else if (retention != null && key.state() == MasterKeyState.RETIRED && key.hasKeyBytes()
        && KeyringKeyIds.isMasterKeyId(key.id()) && !referenced && !key.since().plus(retention).isAfter(now)) {
        // Only keyring master keys (mk:) lose their bytes here: they wrap data keys and sign anchor logs, so the rows
        // and logs above are every reference. A retired legacy key may still seal items; its removal is a later
        // ADR-0026 step.
        copy = key.withoutKeyBytes();
        removed++;
      } else {
        copy = key.inState(key.state(), key.since());
      }
      next.add(copy);
    }
    long stillCompromised = next.stream().filter(MasterKey::compromised).count();
    if (stillCompromised > 0)
      // Repeated on every start until the re-wrap finishes: the leaked keys are still in the keyring file.
      LOG.warn(
        "{} compromised master keys still hold their bytes in the keyring file: {} data keys could not be "
          + "re-wrapped under the active key, {} do not unwrap with it, and rollback anchor logs still name {} other "
          + "master keys. Restore or delete those data keys, or re-anchor those logs, and start Keynest again.",
        stillCompromised, result.failed(), result.unreadable(), anchoredOther(anchored, keyring));
    if (retired + reopened + removed + compromised == 0) {
      next.forEach(MasterKey::destroy);
      return keyring;
    }
    KeyringFile changed = keyring.withKeys(next);
    replace(keyring, changed);
    if (retired > 0)
      LOG.info("{} master keys retired: every data key is wrapped under the active key and unwraps with it.", retired);
    if (reopened > 0)
      LOG.warn("{} retired master keys are retiring again: stored data keys or rollback anchor logs still name them.",
        reopened);
    if (compromised > 0)
      LOG.warn("{} compromised master keys retired and their key bytes were removed from the keyring file: every data "
        + "key is wrapped under the active key and unwraps with it. Back up the Keynest state directory now; older "
        + "database backups need a keyring backup from their own time to be restored.", compromised);
    if (removed > 0)
      LOG.info("Removed the key bytes of {} retired master keys after the retention period; their IDs stay in the "
        + "keyring file.", removed);
    keyring.destroy();
    return changed;
  }

  /** How many of the master keys anchor logs name are not {@code keyring}'s active key. */
  private static long anchoredOther(Set<String> anchored, KeyringFile keyring) {
    return anchored.stream().filter(id -> !id.equals(keyring.active().id())).count();
  }

  /**
   * ADR-0026 §3 steps 3 and 4 for the rollback anchor: re-signs the logs under {@code keyring}'s active key, then returns
   * the master keys logs still name, which stay retiring and keep their bytes. An unreadable log throws, so housekeeping
   * changes nothing (ADR-0026 §3 step 4 fails closed). In the running API a log a vault write creates while the keys
   * switch may still name the old key after this read; the old key then keeps its bytes (no retention runs there), and
   * the next start re-signs that log or reopens the key.
   */
  private Set<String> anchorReferences(KeyringFile keyring) {
    AnchorLog.Resigned resigned = anchors.resign(keyring);
    if (resigned.resigned() > 0)
      LOG.info("Re-signed {} rollback anchor logs under the active master key {}.", resigned.resigned(),
        keyring.active().id());
    if (resigned.left() > 0)
      LOG.warn("{} rollback anchor logs could not be re-signed under the active master key; the master keys they name "
        + "are not retired and keep any bytes they still have until a later start or rotation re-signs them, or they "
        + "are re-anchored.", resigned.left());
    return anchors.namedKeyIds(keyring);
  }

  /** Writes {@code next}; on failure it is destroyed and {@code current} stays the caller's to destroy. */
  private void replace(KeyringFile current, KeyringFile next) {
    try {
      installer.install(next);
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
    return code(keyring, action, KeyringCodes.ALL);
  }

  private static String code(KeyringFile keyring, KeyringCodes.Action action, String scope) {
    byte[] key = keyring.active().keyCopy();
    try {
      return KeyringCodes.compute(key, action, scope, keyring.epoch(), keyring.counter());
    } finally {
      Arrays.fill(key, (byte) 0);
    }
  }

  private static IllegalStateException refused(String setting) {
    return new IllegalStateException(setting + " refused: the code does not match. A code works once, and only until "
      + "the next keyring operation; remove the setting, or start with " + setting + "=request for a new code");
  }
}
