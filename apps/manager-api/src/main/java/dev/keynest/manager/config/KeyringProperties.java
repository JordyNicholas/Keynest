package dev.keynest.manager.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * The keyring (ADR-0026 §2) and the Keynest state directory that holds it (ADR-0025 §2).
 *
 * <p>
 * ADR-0026 makes the keyring the default. During the first implementation slice it stays off by default, so that each
 * pull request ships a complete, reversible step; the last pull request of the slice turns it on.
 */
@ConfigurationProperties(prefix = "keynest.keyring")
public class KeyringProperties {

  /** The value of a code action setting that asks a start to issue a one-time code and stop. */
  public static final String REQUEST = "request";

  private static final Pattern CODE = Pattern.compile("[A-Z2-7]{16}");

  /**
   * Whether {@code value} has the form of a keyring one-time code: 16 base32 characters, case and surrounding space
   * ignored. Only the form is checked here; the keyring checks the code itself.
   */
  public static boolean isCode(String value) {
    return value != null && CODE.matcher(value.strip().toUpperCase(Locale.ROOT)).matches();
  }

  /** The scope of a data key rotation that covers every user. */
  public static final String ALL_USERS = "all";

  private static final Pattern USER_ID = Pattern
    .compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");

  /**
   * The scope of a data key rotation in the form its code binds: {@code all} for a blank value or {@code all}, a user ID
   * in lower case, or {@code null} when {@code value} is neither.
   */
  public static String normalizedScope(String value) {
    String scope = value == null ? "" : value.strip().toLowerCase(Locale.ROOT);
    if (scope.isEmpty() || scope.equals(ALL_USERS))
      return ALL_USERS;
    return USER_ID.matcher(scope).matches() ? scope : null;
  }

  /** With {@code false}, the vault key lives only in {@code keynest.vault.key-hex}, as before ADR-0026. */
  private boolean enabled = true;

  private final Cache cache = new Cache();

  private final Migration migration = new Migration();

  private final Rotation rotation = new Rotation();

  /**
   * ADR-0026 §4: {@code allow} reads items still sealed with the legacy key; {@code refuse} refuses them, and startup
   * refuses it while any stored item still uses that key. Raised after {@code keynest.vault.seal-floor=v2}.
   */
  private LegacyFloor legacyFloor = LegacyFloor.ALLOW;

  /**
   * ADR-0026 §3: a manual master key rotation. {@code request} writes a one-time code to
   * {@code keyring/codes/rotate.code} in the state directory and stops; the code performs the rotation.
   */
  private String rotate = "";

  /**
   * The acknowledgement that a rotation activates a master key no confirmed backup of the state directory holds: the
   * code a rotation request writes to {@code keyring/codes/rotate-unbacked.code} in that case.
   */
  private String rotateUnbacked = "";

  /**
   * ADR-0026 §3: records that the state directory was backed up since the last rotation. {@code request} writes a
   * one-time code to {@code keyring/codes/backup-confirmed.code} and stops; the code records the confirmation.
   */
  private String backupConfirmed = "";

  /**
   * ADR-0026 §3: rotates per-user data keys. {@code request} writes a one-time code for {@link #getScope()} to
   * {@code keyring/codes/rotate-data-keys.code} and stops; the code moves each active data key in that scope to
   * {@code retiring}, so new writes use a new data key and the background reseal moves the items.
   */
  private String rotateDataKeys = "";

  /** Which data keys {@link #getRotateDataKeys()} rotates: {@code all} (the default) or one user ID. */
  private String scope = "";

  /**
   * ADR-0026 §3: the compromise procedure, the response to a suspected leak of a master key or of the keyring file.
   * {@code request} writes a one-time code to {@code keyring/codes/compromise.code} and stops; the code replaces every
   * master key and data key in use and removes the old master keys' bytes once nothing needs them.
   */
  private String compromise = "";

  /** How long a retired master key keeps its bytes, so older database backups can still be restored (ADR-0026 §3). */
  private Duration retiredRetention = Duration.ofDays(365);

  /**
   * ADR-0033 §5, T12: how long after the last confirmed backup of the state directory Manager warns, in the log and in
   * {@code /actuator/health/backup}. Between one day and 365 days.
   */
  private Duration backupWarningAfter = Duration.ofDays(30);

  /**
   * ADR-0026 §5: a path to write an encrypted copy of the keyring to. The start writes it, never over an existing file,
   * and stops; left set, the next start refuses because the file exists.
   */
  private String backup = "";

  /**
   * The file that holds the keyring backup passphrase ({@code KEYNEST_KEYRING_BACKUP_PASSPHRASE_FILE}), for a backup or
   * a restore. Remove it after that start.
   */
  private String backupPassphraseFile = "";

  /**
   * ADR-0026 §5: restores the keyring backup at {@link #getRestoreFrom()}. {@code request} works out the merged keyring,
   * writes a one-time code to {@code keyring/codes/restore.code} and stops; the code performs the restore.
   */
  private String restore = "";

  /**
   * The keyring backup file a restore reads. ADR-0026 §5 names it {@code keynest.keyring.restore.from}; it is
   * {@code restore-from} here because {@code restore} is itself a value.
   */
  private String restoreFrom = "";

  public String getRotate() {
    return rotate;
  }

  public void setRotate(String rotate) {
    this.rotate = rotate;
  }

  public String getRotateUnbacked() {
    return rotateUnbacked;
  }

  public void setRotateUnbacked(String rotateUnbacked) {
    this.rotateUnbacked = rotateUnbacked;
  }

  public String getBackupConfirmed() {
    return backupConfirmed;
  }

  public void setBackupConfirmed(String backupConfirmed) {
    this.backupConfirmed = backupConfirmed;
  }

  public String getRotateDataKeys() {
    return rotateDataKeys;
  }

  public void setRotateDataKeys(String rotateDataKeys) {
    this.rotateDataKeys = rotateDataKeys;
  }

  public String getScope() {
    return scope;
  }

  public void setScope(String scope) {
    this.scope = scope;
  }

  public String getCompromise() {
    return compromise;
  }

  public void setCompromise(String compromise) {
    this.compromise = compromise;
  }

  public Duration getRetiredRetention() {
    return retiredRetention;
  }

  public void setRetiredRetention(Duration retiredRetention) {
    this.retiredRetention = retiredRetention;
  }

  public Duration getBackupWarningAfter() {
    return backupWarningAfter;
  }

  public void setBackupWarningAfter(Duration backupWarningAfter) {
    this.backupWarningAfter = backupWarningAfter;
  }

  public String getBackup() {
    return backup;
  }

  public void setBackup(String backup) {
    this.backup = backup;
  }

  public String getBackupPassphraseFile() {
    return backupPassphraseFile;
  }

  public void setBackupPassphraseFile(String backupPassphraseFile) {
    this.backupPassphraseFile = backupPassphraseFile;
  }

  public String getRestore() {
    return restore;
  }

  public void setRestore(String restore) {
    this.restore = restore;
  }

  public String getRestoreFrom() {
    return restoreFrom;
  }

  public void setRestoreFrom(String restoreFrom) {
    this.restoreFrom = restoreFrom;
  }

  /**
   * ADR-0026 §2: how the keyring file is protected at rest. {@code none} (the default) relies on the state directory's
   * file permissions; {@code passphrase} encrypts the file under a key derived with Argon2id from the unlock secret in
   * {@link #getUnlockFile()}.
   */
  private Unlock unlock = Unlock.NONE;

  /**
   * The file that holds the unlock secret ({@code KEYNEST_KEYRING_UNLOCK_FILE}). With {@code passphrase} and no file, a
   * start with a terminal asks for the secret, and a start without one refuses.
   */
  private String unlockFile = "";

  /**
   * ADR-0026 §2: changes the unlock secret, or the mode. {@code request} writes a one-time code to
   * {@code keyring/codes/unlock-change.code} and stops; the code rewrites the keyring file and stops. The target is
   * {@code passphrase} with the secret in {@link #getNewUnlockFile()} when that is set, and {@code none} otherwise.
   */
  private String unlockChange = "";

  /** The file that holds the new unlock secret for {@link #getUnlockChange()} ({@code KEYNEST_KEYRING_NEW_UNLOCK_FILE}). */
  private String newUnlockFile = "";

  public Unlock getUnlock() {
    return unlock;
  }

  public void setUnlock(Unlock unlock) {
    this.unlock = unlock;
  }

  public String getUnlockFile() {
    return unlockFile;
  }

  public void setUnlockFile(String unlockFile) {
    this.unlockFile = unlockFile;
  }

  public String getUnlockChange() {
    return unlockChange;
  }

  public void setUnlockChange(String unlockChange) {
    this.unlockChange = unlockChange;
  }

  public String getNewUnlockFile() {
    return newUnlockFile;
  }

  public void setNewUnlockFile(String newUnlockFile) {
    this.newUnlockFile = newUnlockFile;
  }

  /** The keyring file's unlock modes (ADR-0026 §2). */
  public enum Unlock {
    NONE, PASSPHRASE
  }

  /** The legacy key floor values. */
  public enum LegacyFloor {
    ALLOW, REFUSE
  }

  public Migration getMigration() {
    return migration;
  }

  public LegacyFloor getLegacyFloor() {
    return legacyFloor;
  }

  public void setLegacyFloor(LegacyFloor legacyFloor) {
    this.legacyFloor = legacyFloor;
  }

  /** Whether reads refuse the legacy key (ADR-0026 §4). */
  public boolean legacyRefused() {
    return legacyFloor == LegacyFloor.REFUSE;
  }

  public Cache getCache() {
    return cache;
  }

  public boolean isEnabled() {
    return enabled;
  }

  public void setEnabled(boolean enabled) {
    this.enabled = enabled;
  }

  public Rotation getRotation() {
    return rotation;
  }

  /** Scheduled master key rotation (ADR-0026 §3). */
  public static class Rotation {

    /** The value of {@link #cron} that disables scheduled rotation. */
    public static final String DISABLED = "-";

    /**
     * A Spring 6-field cron expression, seconds first, in server time; {@code -} disables scheduled rotation. The
     * default is 04:00 on January 1 and July 1.
     */
    private String cron = "0 0 4 1 1,7 *";

    public String getCron() {
      return cron;
    }

    public void setCron(String cron) {
      this.cron = cron;
    }
  }

  /**
   * Moving an upgraded installation from the legacy key to per-user data keys (ADR-0026 §4). The pass itself is the
   * ADR-0024 Seal migration, which then reseals each row to its user's data key.
   */
  public static class Migration {

    /** With {@code true}, new writes use data keys and the migration pass moves stored items to them. */
    private boolean enabled;

    public boolean isEnabled() {
      return enabled;
    }

    public void setEnabled(boolean enabled) {
      this.enabled = enabled;
    }
  }

  /** The in-memory cache of unwrapped data keys (ADR-0026 §1). */
  public static class Cache {

    /** The most unwrapped data keys held at once. */
    private int maxEntries = 1024;

    /** How long an unused data key stays cached. */
    private Duration idleTimeout = Duration.ofMinutes(10);

    public int getMaxEntries() {
      return maxEntries;
    }

    public void setMaxEntries(int maxEntries) {
      this.maxEntries = maxEntries;
    }

    public Duration getIdleTimeout() {
      return idleTimeout;
    }

    public void setIdleTimeout(Duration idleTimeout) {
      this.idleTimeout = idleTimeout;
    }
  }
}
