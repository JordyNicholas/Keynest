package dev.keynest.manager.config;

import jakarta.annotation.PostConstruct;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.stereotype.Component;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;

import java.time.Duration;
import java.util.Arrays;
import java.util.HexFormat;

/** Fails application startup before an unsafe vault key can serve requests. */
@Component
public class VaultKeyValidator {

  private final VaultKeyProperties properties;
  private final KeyringProperties keyring;
  private final Environment environment;

  public VaultKeyValidator(VaultKeyProperties properties, KeyringProperties keyring, Environment environment) {
    this.properties = properties;
    this.keyring = keyring;
    this.environment = environment;
  }

  @PostConstruct
  void validate() {
    validateSealSettings();
    validateAnchorCompaction();
    validateKeyringSettings();
    // ADR-0026 §4: with the legacy floor raised, the API no longer reads the environment key at all.
    if (keyring.isEnabled() && keyring.legacyRefused())
      return;
    String keyHex = properties.getKeyHex();
    if (keyHex == null || keyHex.isBlank()) {
      // ADR-0026 §2: once the keyring holds the legacy key, the operator may remove the environment key. The keyring
      // startup refuses a keyring that cannot supply it.
      if (keyring.isEnabled())
        return;
      throw new IllegalStateException("keynest.vault.key-hex is required");
    }

    byte[] key;
    try {
      key = HexFormat.of().parseHex(keyHex);
    } catch (IllegalArgumentException exception) {
      throw new IllegalStateException("keynest.vault.key-hex must be valid hexadecimal", exception);
    }
    try {
      if (key.length != 32) {
        throw new IllegalStateException("keynest.vault.key-hex must decode to 32 bytes");
      }
    } finally {
      Arrays.fill(key, (byte) 0);
    }

    String keyId = properties.getKeyId();
    if (keyId == null || keyId.isBlank()) {
      throw new IllegalStateException("keynest.vault.key-id is required");
    }
    if (properties.getSealFormat() == VaultKeyProperties.SealWriteFormat.V2 && !sealV2KeyId(keyId)) {
      throw new IllegalStateException(
        "keynest.vault.key-id must be 1 to 255 UTF-8 bytes without NUL when keynest.vault.seal-format=v2");
    }

    boolean production = environment.acceptsProfiles(Profiles.of("prod", "production"));
    boolean demoKey = VaultKeyProperties.DEMO_KEY_HEX.equalsIgnoreCase(keyHex);
    if (demoKey && (production || !properties.isAllowDemoKey())) {
      throw new IllegalStateException("the documented demo vault key is forbidden; configure KEYNEST_VAULT_KEY_HEX");
    }
  }

  private void validateSealSettings() {
    if (properties.getSealFormat() == null) {
      throw new IllegalStateException("keynest.vault.seal-format must be v1 or v2");
    }
    if (properties.getSealFloor() == null) {
      throw new IllegalStateException("keynest.vault.seal-floor must be v1 or v2");
    }
    boolean v2Writer = properties.getSealFormat() == VaultKeyProperties.SealWriteFormat.V2;
    if (properties.getSealFloor() == VaultKeyProperties.SealWriteFormat.V2 && !v2Writer) {
      throw new IllegalStateException("keynest.vault.seal-floor=v2 requires keynest.vault.seal-format=v2");
    }
    // ADR-0025 §1 and ADR-0026 §4: the AAD floor is raised after the Seal floor, because only Seal v2 writes use item
    // AAD v2.
    if (properties.getAadFloor() == null) {
      throw new IllegalStateException("keynest.vault.aad-floor must be v1 or v2");
    }
    if (properties.getAadFloor() == VaultKeyProperties.AadFloor.V2
      && properties.getSealFloor() != VaultKeyProperties.SealWriteFormat.V2) {
      throw new IllegalStateException(
        "keynest.vault.aad-floor=v2 requires keynest.vault.seal-floor=v2; raise the Seal floor first");
    }
    var migration = properties.getSealMigration();
    if (migration.isEnabled() && !v2Writer) {
      throw new IllegalStateException("keynest.vault.seal-migration.enabled requires keynest.vault.seal-format=v2");
    }
    if (migration.getBatchSize() < 1 || migration.getBatchSize() > 1000) {
      throw new IllegalStateException("keynest.vault.seal-migration.batch-size must be 1 to 1000");
    }
    if (migration.getIntervalMillis() < 100 || migration.getIntervalMillis() > 3_600_000) {
      throw new IllegalStateException("keynest.vault.seal-migration.interval-millis must be 100 to 3600000");
    }
  }

  /** ADR-0026 §4: the migration and the legacy floor need the keyring, Seal v2 writes, and the floors in order. */
  private void validateKeyringSettings() {
    if (keyring.getLegacyFloor() == null)
      throw new IllegalStateException("keynest.keyring.legacy-floor must be allow or refuse");
    boolean v2Writer = properties.getSealFormat() == VaultKeyProperties.SealWriteFormat.V2;
    if (keyring.getMigration().isEnabled()) {
      if (!keyring.isEnabled())
        throw new IllegalStateException("keynest.keyring.migration.enabled requires keynest.keyring.enabled=true");
      if (!v2Writer)
        throw new IllegalStateException("keynest.keyring.migration.enabled requires keynest.vault.seal-format=v2");
    }
    validateKeyringActions();
    validateRotationSchedule();
    if (keyring.legacyRefused()) {
      if (!keyring.isEnabled())
        throw new IllegalStateException("keynest.keyring.legacy-floor=refuse requires keynest.keyring.enabled=true");
      if (properties.getSealFloor() != VaultKeyProperties.SealWriteFormat.V2)
        throw new IllegalStateException(
          "keynest.keyring.legacy-floor=refuse requires keynest.vault.seal-floor=v2; raise the Seal floor first");
    }
  }

  /**
   * ADR-0025 §2: the compaction schedule is a Spring 6-field cron expression, seconds first, or {@code -}, and the size
   * threshold is at least one record. Checked whether or not the anchor is on, so turning it on never meets a bad value.
   */
  private void validateAnchorCompaction() {
    VaultKeyProperties.Anchor.Compaction compaction = properties.getAnchor().getCompaction();
    String cron = compaction.getCron();
    if (!VaultKeyProperties.Anchor.Compaction.DISABLED.equals(cron)) {
      String expected = "keynest.vault.anchor.compaction.cron must be a 6-field cron expression with seconds first, "
        + "such as 0 30 3 * * *, or - to turn scheduled compaction off";
      if (cron == null || cron.isBlank() || !cron.equals(cron.strip()) || cron.split("\\s+").length != 6)
        throw new IllegalStateException(expected);
      try {
        CronExpression.parse(cron);
      } catch (IllegalArgumentException e) {
        throw new IllegalStateException(expected);
      }
    }
    if (compaction.getMinRecords() < 1)
      throw new IllegalStateException("keynest.vault.anchor.compaction.min-records must be at least 1");
  }

  /**
   * ADR-0026 §3: the rotation schedule is a Spring 6-field cron expression, seconds first, or {@code -}. A 5-field
   * expression is refused rather than read with its fields shifted.
   */
  private void validateRotationSchedule() {
    // The scheduler reads the raw value, so a padded "- " or " 0 0 4 1 1,7 *" is refused here, not at registration.
    String cron = keyring.getRotation().getCron();
    if (KeyringProperties.Rotation.DISABLED.equals(cron))
      return;
    String expected = "keynest.keyring.rotation.cron must be a 6-field cron expression with seconds first, such as "
      + "0 0 4 1 1,7 *, or - to turn scheduled rotation off";
    if (cron == null || cron.isBlank() || !cron.equals(cron.strip()) || cron.split("\\s+").length != 6)
      throw new IllegalStateException(expected);
    try {
      CronExpression.parse(cron);
    } catch (IllegalArgumentException e) {
      throw new IllegalStateException(expected);
    }
  }

  /**
   * ADR-0026 §3: the code actions need the keyring; each value is {@code request} or a code, and one action runs per
   * start. Values are never repeated in a message.
   */
  private void validateKeyringActions() {
    Duration retention = keyring.getRetiredRetention();
    if (retention == null || retention.isNegative())
      throw new IllegalStateException("keynest.keyring.retired-retention must not be negative");
    Duration warning = keyring.getBackupWarningAfter();
    if (warning == null || warning.compareTo(Duration.ofDays(1)) < 0 || warning.compareTo(Duration.ofDays(365)) > 0)
      throw new IllegalStateException("keynest.keyring.backup-warning-after must be between 1d and 365d");
    String rotate = strip(keyring.getRotate());
    String rotateUnbacked = strip(keyring.getRotateUnbacked());
    String backupConfirmed = strip(keyring.getBackupConfirmed());
    String rotateDataKeys = strip(keyring.getRotateDataKeys());
    String scope = strip(keyring.getScope());
    String compromise = strip(keyring.getCompromise());
    String backup = strip(keyring.getBackup());
    String restore = strip(keyring.getRestore());
    String restoreFrom = strip(keyring.getRestoreFrom());
    if (!restoreFrom.isEmpty() && restore.isEmpty())
      throw new IllegalStateException("keynest.keyring.restore-from requires keynest.keyring.restore");
    if (!scope.isEmpty() && rotateDataKeys.isEmpty())
      throw new IllegalStateException("keynest.keyring.scope requires keynest.keyring.rotate-data-keys");
    validateUnlock();
    String unlockChange = strip(keyring.getUnlockChange());
    if (rotate.isEmpty() && rotateUnbacked.isEmpty() && backupConfirmed.isEmpty() && rotateDataKeys.isEmpty()
      && compromise.isEmpty() && backup.isEmpty() && restore.isEmpty() && unlockChange.isEmpty())
      return;
    if (!keyring.isEnabled())
      throw new IllegalStateException("keyring code actions require keynest.keyring.enabled=true");
    int actions = (rotate.isEmpty() ? 0 : 1) + (backupConfirmed.isEmpty() ? 0 : 1) + (rotateDataKeys.isEmpty() ? 0 : 1)
      + (compromise.isEmpty() ? 0 : 1) + (backup.isEmpty() ? 0 : 1) + (restore.isEmpty() ? 0 : 1)
      + (unlockChange.isEmpty() ? 0 : 1);
    if (actions > 1)
      throw new IllegalStateException("keynest.keyring.rotate, backup-confirmed, rotate-data-keys, compromise, backup, "
        + "restore and unlock-change cannot be set together; run one per start");
    requestOrCode("keynest.keyring.unlock-change", unlockChange);
    requestOrCode("keynest.keyring.rotate", rotate);
    requestOrCode("keynest.keyring.backup-confirmed", backupConfirmed);
    requestOrCode("keynest.keyring.rotate-data-keys", rotateDataKeys);
    requestOrCode("keynest.keyring.compromise", compromise);
    if (KeyringProperties.normalizedScope(scope) == null)
      throw new IllegalStateException("keynest.keyring.scope must be all or a user ID");
    requestOrCode("keynest.keyring.restore", restore);
    if (!restore.isEmpty() && restoreFrom.isEmpty())
      throw new IllegalStateException(
        "keynest.keyring.restore requires keynest.keyring.restore-from, the keyring " + "backup file to restore");
    if ((!backup.isEmpty() || !restore.isEmpty()) && strip(keyring.getBackupPassphraseFile()).isEmpty())
      throw new IllegalStateException("keynest.keyring.backup and keynest.keyring.restore require "
        + "KEYNEST_KEYRING_BACKUP_PASSPHRASE_FILE (keynest.keyring.backup-passphrase-file)");
    if (!rotateUnbacked.isEmpty()) {
      if (!KeyringProperties.isCode(rotateUnbacked))
        throw new IllegalStateException("keynest.keyring.rotate-unbacked must be a code of 16 letters and digits");
      if (rotate.isEmpty() || KeyringProperties.REQUEST.equalsIgnoreCase(rotate))
        throw new IllegalStateException(
          "keynest.keyring.rotate-unbacked requires keynest.keyring.rotate set to a code");
    }
  }

  /**
   * ADR-0026 §2: the unlock settings need the keyring; the unlock file only means something in {@code passphrase} mode,
   * and the new unlock file only with {@code unlock-change}. Switching to {@code none} needs no new file, and a change
   * that stays in {@code none} is refused.
   */
  private void validateUnlock() {
    KeyringProperties.Unlock mode = keyring.getUnlock() == null ? KeyringProperties.Unlock.NONE : keyring.getUnlock();
    String unlockFile = strip(keyring.getUnlockFile());
    String unlockChange = strip(keyring.getUnlockChange());
    String newUnlockFile = strip(keyring.getNewUnlockFile());
    if (!keyring.isEnabled() && (mode != KeyringProperties.Unlock.NONE || !unlockFile.isEmpty()
      || !unlockChange.isEmpty() || !newUnlockFile.isEmpty()))
      throw new IllegalStateException("keynest.keyring.unlock settings require keynest.keyring.enabled=true");
    if (!unlockFile.isEmpty() && mode != KeyringProperties.Unlock.PASSPHRASE)
      throw new IllegalStateException(
        "KEYNEST_KEYRING_UNLOCK_FILE (keynest.keyring.unlock-file) requires keynest.keyring.unlock=passphrase");
    if (!newUnlockFile.isEmpty() && unlockChange.isEmpty())
      throw new IllegalStateException(
        "KEYNEST_KEYRING_NEW_UNLOCK_FILE (keynest.keyring.new-unlock-file) requires keynest.keyring.unlock-change");
    if (!unlockChange.isEmpty() && mode == KeyringProperties.Unlock.NONE && newUnlockFile.isEmpty())
      throw new IllegalStateException("keynest.keyring.unlock-change with keynest.keyring.unlock=none requires "
        + "KEYNEST_KEYRING_NEW_UNLOCK_FILE, the file that holds the new unlock secret");
  }

  private static void requestOrCode(String setting, String value) {
    if (!value.isEmpty() && !KeyringProperties.REQUEST.equalsIgnoreCase(value) && !KeyringProperties.isCode(value))
      throw new IllegalStateException(setting + " must be request or a code of 16 letters and digits");
  }

  private static String strip(String value) {
    return value == null ? "" : value.strip();
  }

  /** Seal v2 key IDs (ADR-0024 §1): 1 to 255 bytes of strict UTF-8 without NUL. */
  static boolean sealV2KeyId(String keyId) {
    try {
      ByteBuffer encoded = StandardCharsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT).encode(CharBuffer.wrap(keyId));
      int length = encoded.remaining();
      return length >= 1 && length <= 255 && keyId.indexOf('\0') < 0;
    } catch (CharacterCodingException e) {
      return false;
    }
  }
}
