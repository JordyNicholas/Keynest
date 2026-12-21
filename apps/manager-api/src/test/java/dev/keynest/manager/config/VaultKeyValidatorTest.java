package dev.keynest.manager.config;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class VaultKeyValidatorTest {

  @Test
  void acceptsExplicitNonDemoKey() {
    VaultKeyProperties properties = properties("ab".repeat(32), false);

    assertThatCode(() -> validator(properties).validate()).doesNotThrowAnyException();
  }

  @Test
  void rejectsMissingKey() {
    VaultKeyProperties properties = properties("", false);

    assertThatThrownBy(() -> validator(properties).validate()).isInstanceOf(IllegalStateException.class)
      .hasMessageContaining("key-hex is required");
  }

  @Test
  void rejectsInvalidKeyLength() {
    VaultKeyProperties properties = properties("ab", false);

    assertThatThrownBy(() -> validator(properties).validate()).isInstanceOf(IllegalStateException.class)
      .hasMessageContaining("32 bytes");
  }

  @Test
  void rejectsDemoKeyWithoutExplicitDevelopmentOptIn() {
    VaultKeyProperties properties = properties(VaultKeyProperties.DEMO_KEY_HEX, false);

    assertThatThrownBy(() -> validator(properties).validate()).isInstanceOf(IllegalStateException.class)
      .hasMessageContaining("demo vault key is forbidden");
  }

  @Test
  void acceptsDemoKeyWithExplicitDevelopmentOptIn() {
    VaultKeyProperties properties = properties(VaultKeyProperties.DEMO_KEY_HEX, true);

    assertThatCode(() -> validator(properties).validate()).doesNotThrowAnyException();
  }

  @Test
  void productionProfileRejectsDemoKeyEvenWhenOptedIn() {
    VaultKeyProperties properties = properties(VaultKeyProperties.DEMO_KEY_HEX, true);
    MockEnvironment environment = new MockEnvironment();
    environment.setActiveProfiles("prod");

    assertThatThrownBy(() -> new VaultKeyValidator(properties, keyringOff(), environment).validate())
      .isInstanceOf(IllegalStateException.class).hasMessageContaining("demo vault key is forbidden");
  }

  @Test
  void sealV2RequiresAKeyIdTheV2HeaderCanCarry() {
    for (String keyId : java.util.List.of("x".repeat(256), "\u96ea".repeat(86), "a\u0000b", "\ud800")) {
      VaultKeyProperties properties = properties("ab".repeat(32), false);
      properties.setKeyId(keyId);
      properties.setSealFormat(VaultKeyProperties.SealWriteFormat.V2);
      assertThatThrownBy(() -> validator(properties).validate()).isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("1 to 255 UTF-8 bytes without NUL");
    }
    for (String keyId : java.util.List.of("k", "x".repeat(255), "\u96ea".repeat(85), "vault-v1")) {
      VaultKeyProperties properties = properties("ab".repeat(32), false);
      properties.setKeyId(keyId);
      properties.setSealFormat(VaultKeyProperties.SealWriteFormat.V2);
      assertThatCode(() -> validator(properties).validate()).doesNotThrowAnyException();
    }
  }

  @Test
  void theDefaultV1WriterKeepsTodaysKeyIdRules() {
    VaultKeyProperties properties = properties("ab".repeat(32), false);
    assertThat(properties.getSealFormat()).isEqualTo(VaultKeyProperties.SealWriteFormat.V1);
    properties.setKeyId("x".repeat(300));
    assertThatCode(() -> validator(properties).validate()).doesNotThrowAnyException();
    properties.setSealFormat(null);
    assertThatThrownBy(() -> validator(properties).validate()).isInstanceOf(IllegalStateException.class)
      .hasMessageContaining("seal-format");
  }

  @Test
  void theFloorAndTheMigrationNeedTheV2Writer() {
    VaultKeyProperties floor = properties("ab".repeat(32), false);
    floor.setSealFloor(VaultKeyProperties.SealWriteFormat.V2);
    assertThatThrownBy(() -> validator(floor).validate()).isInstanceOf(IllegalStateException.class)
      .hasMessageContaining("seal-floor=v2 requires keynest.vault.seal-format=v2");
    floor.setSealFormat(VaultKeyProperties.SealWriteFormat.V2);
    assertThatCode(() -> validator(floor).validate()).doesNotThrowAnyException();
    floor.setSealFloor(null);
    assertThatThrownBy(() -> validator(floor).validate()).hasMessageContaining("seal-floor must be v1 or v2");

    VaultKeyProperties migration = properties("ab".repeat(32), false);
    migration.getSealMigration().setEnabled(true);
    assertThatThrownBy(() -> validator(migration).validate()).isInstanceOf(IllegalStateException.class)
      .hasMessageContaining("seal-migration.enabled requires keynest.vault.seal-format=v2");
    migration.setSealFormat(VaultKeyProperties.SealWriteFormat.V2);
    assertThatCode(() -> validator(migration).validate()).doesNotThrowAnyException();
  }

  @Test
  void theItemAadFloorNeedsTheSealFloorFirst() {
    VaultKeyProperties floor = properties("ab".repeat(32), false);
    floor.setSealFormat(VaultKeyProperties.SealWriteFormat.V2);
    floor.setAadFloor(VaultKeyProperties.AadFloor.V2);
    assertThatThrownBy(() -> validator(floor).validate()).isInstanceOf(IllegalStateException.class)
      .hasMessage("keynest.vault.aad-floor=v2 requires keynest.vault.seal-floor=v2; raise the Seal floor first");
    floor.setSealFloor(VaultKeyProperties.SealWriteFormat.V2);
    assertThatCode(() -> validator(floor).validate()).doesNotThrowAnyException();
    floor.setAadFloor(null);
    assertThatThrownBy(() -> validator(floor).validate()).hasMessage("keynest.vault.aad-floor must be v1 or v2");
  }

  @Test
  void migrationBatchesAndIntervalsAreBounded() {
    for (int size : new int[]{0, -1, 1001}) {
      VaultKeyProperties properties = properties("ab".repeat(32), false);
      properties.getSealMigration().setBatchSize(size);
      assertThatThrownBy(() -> validator(properties).validate()).hasMessageContaining("batch-size must be 1 to 1000");
    }
    for (long interval : new long[]{99, 3_600_001}) {
      VaultKeyProperties properties = properties("ab".repeat(32), false);
      properties.getSealMigration().setIntervalMillis(interval);
      assertThatThrownBy(() -> validator(properties).validate()).hasMessageContaining("interval-millis");
    }
    VaultKeyProperties edges = properties("ab".repeat(32), false);
    edges.getSealMigration().setBatchSize(1000);
    edges.getSealMigration().setIntervalMillis(100);
    assertThatCode(() -> validator(edges).validate()).doesNotThrowAnyException();
  }

  @Test
  void keyringOnAllowsARemovedEnvironmentKeyButStillChecksSealSettings() {
    KeyringProperties keyring = keyringOff();
    keyring.setEnabled(true);
    for (String blank : new String[]{null, "", "  "}) {
      VaultKeyProperties properties = properties(blank, false);
      assertThatCode(() -> new VaultKeyValidator(properties, keyring, new MockEnvironment()).validate())
        .doesNotThrowAnyException();
    }
    VaultKeyProperties badFloor = properties("", false);
    badFloor.setSealFloor(VaultKeyProperties.SealWriteFormat.V2);
    assertThatThrownBy(() -> new VaultKeyValidator(badFloor, keyring, new MockEnvironment()).validate())
      .hasMessageContaining("seal-floor=v2 requires");
  }

  @Test
  void keyringOffStillRequiresTheEnvironmentKey() {
    VaultKeyProperties properties = properties("", false);
    assertThatThrownBy(() -> validator(properties).validate()).hasMessageContaining("key-hex is required");
  }

  @Test
  void keyringOnStillChecksASetEnvironmentKey() {
    KeyringProperties keyring = keyringOff();
    keyring.setEnabled(true);
    VaultKeyProperties shortKey = properties("ab".repeat(31), false);
    assertThatThrownBy(() -> new VaultKeyValidator(shortKey, keyring, new MockEnvironment()).validate())
      .hasMessageContaining("32 bytes");
    VaultKeyProperties demo = properties(VaultKeyProperties.DEMO_KEY_HEX, false);
    assertThatThrownBy(() -> new VaultKeyValidator(demo, keyring, new MockEnvironment()).validate())
      .hasMessageContaining("demo vault key is forbidden");
  }

  @Test
  void keyringOnRefusesASetEnvironmentKeyWithABlankKeyId() {
    // The hosted Compose file passes an empty KEYNEST_VAULT_KEY_ID when it is not set: a key without its ID is refused.
    KeyringProperties keyring = keyringOff();
    keyring.setEnabled(true);
    for (String blank : new String[]{null, "", "  "}) {
      VaultKeyProperties properties = properties("ab".repeat(32), false);
      properties.setKeyId(blank);
      assertThatThrownBy(() -> new VaultKeyValidator(properties, keyring, new MockEnvironment()).validate())
        .hasMessage("keynest.vault.key-id is required");
    }
  }

  @Test
  void theKeyringMigrationNeedsTheKeyringAndTheV2Writer() {
    KeyringProperties keyring = keyringOff();
    keyring.getMigration().setEnabled(true);
    VaultKeyProperties v2 = properties("ab".repeat(32), false);
    v2.setSealFormat(VaultKeyProperties.SealWriteFormat.V2);
    assertThatThrownBy(() -> new VaultKeyValidator(v2, keyring, new MockEnvironment()).validate())
      .hasMessage("keynest.keyring.migration.enabled requires keynest.keyring.enabled=true");

    keyring.setEnabled(true);
    VaultKeyProperties v1 = properties("ab".repeat(32), false);
    assertThatThrownBy(() -> new VaultKeyValidator(v1, keyring, new MockEnvironment()).validate())
      .hasMessage("keynest.keyring.migration.enabled requires keynest.vault.seal-format=v2");
    assertThatCode(() -> new VaultKeyValidator(v2, keyring, new MockEnvironment()).validate())
      .doesNotThrowAnyException();
  }

  @Test
  void theLegacyFloorNeedsTheKeyringAndTheSealFloorFirst() {
    KeyringProperties keyring = keyringOff();
    keyring.setLegacyFloor(KeyringProperties.LegacyFloor.REFUSE);
    VaultKeyProperties floored = properties("", false);
    floored.setSealFormat(VaultKeyProperties.SealWriteFormat.V2);
    floored.setSealFloor(VaultKeyProperties.SealWriteFormat.V2);
    assertThatThrownBy(() -> new VaultKeyValidator(floored, keyring, new MockEnvironment()).validate())
      .hasMessage("keynest.keyring.legacy-floor=refuse requires keynest.keyring.enabled=true");

    keyring.setEnabled(true);
    VaultKeyProperties sealFloorV1 = properties("", false);
    sealFloorV1.setSealFormat(VaultKeyProperties.SealWriteFormat.V2);
    assertThatThrownBy(() -> new VaultKeyValidator(sealFloorV1, keyring, new MockEnvironment()).validate()).hasMessage(
      "keynest.keyring.legacy-floor=refuse requires keynest.vault.seal-floor=v2; raise the Seal floor first");
    assertThatCode(() -> new VaultKeyValidator(floored, keyring, new MockEnvironment()).validate())
      .doesNotThrowAnyException();
  }

  @Test
  void withTheLegacyFloorRaisedTheEnvironmentKeyIsNotRead() {
    KeyringProperties keyring = keyringOff();
    keyring.setEnabled(true);
    keyring.setLegacyFloor(KeyringProperties.LegacyFloor.REFUSE);
    // Values that would be refused if they were read: they are left alone, and the operator can remove them.
    for (String ignored : new String[]{"ab", VaultKeyProperties.DEMO_KEY_HEX, "not hex"}) {
      VaultKeyProperties properties = properties(ignored, false);
      properties.setSealFormat(VaultKeyProperties.SealWriteFormat.V2);
      properties.setSealFloor(VaultKeyProperties.SealWriteFormat.V2);
      MockEnvironment production = new MockEnvironment();
      production.setActiveProfiles("prod");
      assertThatCode(() -> new VaultKeyValidator(properties, keyring, production).validate())
        .doesNotThrowAnyException();
    }
  }

  @Test
  void anUnsetLegacyFloorIsRefused() {
    KeyringProperties keyring = keyringOff();
    keyring.setLegacyFloor(null);
    assertThatThrownBy(
      () -> new VaultKeyValidator(properties("ab".repeat(32), false), keyring, new MockEnvironment()).validate())
      .hasMessage("keynest.keyring.legacy-floor must be allow or refuse");
  }

  @Test
  void keyringCodeActionsNeedTheKeyringAndTakeRequestOrACode() {
    VaultKeyProperties vault = properties("ab".repeat(32), false);
    KeyringProperties off = keyringOff();
    off.setRotate("request");
    assertThatThrownBy(() -> new VaultKeyValidator(vault, off, new MockEnvironment()).validate())
      .hasMessage("keyring code actions require keynest.keyring.enabled=true");

    for (String good : new String[]{"request", "REQUEST", " abcdefghijklmn27 ", "ABCDEFGHIJKLMNOP"}) {
      KeyringProperties keyring = keyring();
      keyring.setRotate(good);
      assertThatCode(() -> new VaultKeyValidator(vault, keyring, new MockEnvironment()).validate())
        .doesNotThrowAnyException();
      KeyringProperties backup = keyring();
      backup.setBackupConfirmed(good);
      assertThatCode(() -> new VaultKeyValidator(vault, backup, new MockEnvironment()).validate())
        .doesNotThrowAnyException();
    }
    for (String bad : new String[]{"yes", "ABCDEFGHIJKLMNO", "ABCDEFGHIJKLMNO1", "ABCDEFGH IJKLMNOP",
      "secret-value-0"}) {
      KeyringProperties keyring = keyring();
      keyring.setRotate(bad);
      assertThatThrownBy(() -> new VaultKeyValidator(vault, keyring, new MockEnvironment()).validate())
        .hasMessage("keynest.keyring.rotate must be request or a code of 16 letters and digits");
      KeyringProperties backup = keyring();
      backup.setBackupConfirmed(bad);
      assertThatThrownBy(() -> new VaultKeyValidator(vault, backup, new MockEnvironment()).validate())
        .hasMessage("keynest.keyring.backup-confirmed must be request or a code of 16 letters and digits");
    }
  }

  @Test
  void aDataKeyRotationTakesRequestOrACodeAndAScopeOfAllOrOneUser() {
    VaultKeyProperties vault = properties("ab".repeat(32), false);
    KeyringProperties bad = keyring();
    bad.setRotateDataKeys("now");
    assertThatThrownBy(() -> new VaultKeyValidator(vault, bad, new MockEnvironment()).validate())
      .hasMessage("keynest.keyring.rotate-data-keys must be request or a code of 16 letters and digits");
    KeyringProperties scopeAlone = keyring();
    scopeAlone.setScope("all");
    assertThatThrownBy(() -> new VaultKeyValidator(vault, scopeAlone, new MockEnvironment()).validate())
      .hasMessage("keynest.keyring.scope requires keynest.keyring.rotate-data-keys");
    KeyringProperties badScope = keyring();
    badScope.setRotateDataKeys("request");
    badScope.setScope("someone");
    assertThatThrownBy(() -> new VaultKeyValidator(vault, badScope, new MockEnvironment()).validate())
      .hasMessage("keynest.keyring.scope must be all or a user ID");
    for (String scope : new String[]{"", "ALL", " 0f8fad5b-d9cb-469f-a165-70867728950e ",
      "0F8FAD5B-D9CB-469F-A165-70867728950E"}) {
      KeyringProperties good = keyring();
      good.setRotateDataKeys("request");
      good.setScope(scope);
      assertThatCode(() -> new VaultKeyValidator(vault, good, new MockEnvironment()).validate())
        .doesNotThrowAnyException();
    }
    assertThat(KeyringProperties.normalizedScope(" 0F8FAD5B-D9CB-469F-A165-70867728950E "))
      .isEqualTo("0f8fad5b-d9cb-469f-a165-70867728950e");
    assertThat(KeyringProperties.normalizedScope(null)).isEqualTo("all");
    KeyringProperties withRotate = keyring();
    withRotate.setRotateDataKeys("request");
    withRotate.setRotate("request");
    assertThatThrownBy(() -> new VaultKeyValidator(vault, withRotate, new MockEnvironment()).validate())
      .hasMessageContaining("cannot be set together");
  }

  @Test
  void theCompromiseProcedureTakesRequestOrACodeNeedsTheKeyringAndRunsAlone() {
    VaultKeyProperties vault = properties("ab".repeat(32), false);
    for (String value : new String[]{"request", " REQUEST ", "ABCDEFGHIJKLMNOP"}) {
      KeyringProperties good = keyring();
      good.setCompromise(value);
      assertThatCode(() -> new VaultKeyValidator(vault, good, new MockEnvironment()).validate()).as(value)
        .doesNotThrowAnyException();
    }
    KeyringProperties bad = keyring();
    bad.setCompromise("yes");
    assertThatThrownBy(() -> new VaultKeyValidator(vault, bad, new MockEnvironment()).validate())
      .hasMessage("keynest.keyring.compromise must be request or a code of 16 letters and digits");
    KeyringProperties off = keyring();
    off.setEnabled(false);
    off.setCompromise("request");
    assertThatThrownBy(() -> new VaultKeyValidator(vault, off, new MockEnvironment()).validate())
      .hasMessage("keyring code actions require keynest.keyring.enabled=true");
    KeyringProperties withDataKeys = keyring();
    withDataKeys.setCompromise("request");
    withDataKeys.setRotateDataKeys("request");
    assertThatThrownBy(() -> new VaultKeyValidator(vault, withDataKeys, new MockEnvironment()).validate())
      .hasMessageContaining("cannot be set together");
    KeyringProperties withScope = keyring();
    withScope.setCompromise("request");
    withScope.setScope("all");
    assertThatThrownBy(() -> new VaultKeyValidator(vault, withScope, new MockEnvironment()).validate())
      .as("the procedure always covers every user")
      .hasMessage("keynest.keyring.scope requires keynest.keyring.rotate-data-keys");
    assertThat(keyring().getCompromise()).isEmpty();
  }

  @Test
  void theRotationScheduleIsASixFieldCronExpressionOrADash() {
    VaultKeyProperties vault = properties("ab".repeat(32), false);
    assertThat(keyring().getRotation().getCron()).isEqualTo("0 0 4 1 1,7 *");
    for (String cron : new String[]{"0 0 4 1 1,7 *", "0 30 2 * * MON", "-", "0 0 4 1 JAN,JUL ?"}) {
      KeyringProperties good = keyring();
      good.getRotation().setCron(cron);
      assertThatCode(() -> new VaultKeyValidator(vault, good, new MockEnvironment()).validate()).as(cron)
        .doesNotThrowAnyException();
    }
    for (String cron : new String[]{"0 4 1 1,7 *", "0 0 4 1 1,7 * 2027", "", "  ", null, " - ", "- ",
      " 0 30 2 * * MON ", "@yearly", "0 0 25 1 1 *", "0 0 4 1 13 *", "every six months"}) {
      KeyringProperties bad = keyring();
      bad.getRotation().setCron(cron);
      assertThatThrownBy(() -> new VaultKeyValidator(vault, bad, new MockEnvironment()).validate()).as(cron)
        .hasMessage("keynest.keyring.rotation.cron must be a 6-field cron expression with seconds first, such as "
          + "0 0 4 1 1,7 *, or - to turn scheduled rotation off");
    }
  }

  @Test
  void theCompactionScheduleIsASixFieldCronExpressionOrADashAndTheThresholdIsPositive() {
    assertThat(new VaultKeyProperties().getAnchor().getCompaction().getCron()).isEqualTo("0 30 3 * * *");
    assertThat(new VaultKeyProperties().getAnchor().getCompaction().getMinRecords()).isEqualTo(1000);
    for (String cron : new String[]{"0 30 3 * * *", "0 0 * * * *", "-"}) {
      VaultKeyProperties good = properties("ab".repeat(32), false);
      good.getAnchor().getCompaction().setCron(cron);
      assertThatCode(() -> validator(good).validate()).as(cron).doesNotThrowAnyException();
    }
    for (String cron : new String[]{"30 3 * * *", "", " ", null, " - ", " 0 30 3 * * * ", "@daily", "0 61 3 * * *"}) {
      VaultKeyProperties bad = properties("ab".repeat(32), false);
      bad.getAnchor().getCompaction().setCron(cron);
      assertThatThrownBy(() -> validator(bad).validate()).as(cron)
        .hasMessage("keynest.vault.anchor.compaction.cron must be a 6-field cron expression with seconds first, such "
          + "as 0 30 3 * * *, or - to turn scheduled compaction off");
    }
    for (long minRecords : new long[]{0, -1}) {
      VaultKeyProperties bad = properties("ab".repeat(32), false);
      bad.getAnchor().getCompaction().setMinRecords(minRecords);
      assertThatThrownBy(() -> validator(bad).validate())
        .hasMessage("keynest.vault.anchor.compaction.min-records must be at least 1");
    }
  }

  @Test
  void oneKeyringActionRunsPerStartAndTheAcknowledgementGoesWithARotationCode() {
    VaultKeyProperties vault = properties("ab".repeat(32), false);
    KeyringProperties both = keyring();
    both.setRotate("request");
    both.setBackupConfirmed("request");
    assertThatThrownBy(() -> new VaultKeyValidator(vault, both, new MockEnvironment()).validate()).hasMessage(
      "keynest.keyring.rotate, backup-confirmed, rotate-data-keys, compromise, backup, restore and unlock-change "
        + "cannot be set together; run one per start");

    KeyringProperties alone = keyring();
    alone.setRotateUnbacked("ABCDEFGHIJKLMNOP");
    assertThatThrownBy(() -> new VaultKeyValidator(vault, alone, new MockEnvironment()).validate())
      .hasMessage("keynest.keyring.rotate-unbacked requires keynest.keyring.rotate set to a code");
    KeyringProperties withRequest = keyring();
    withRequest.setRotate("request");
    withRequest.setRotateUnbacked("ABCDEFGHIJKLMNOP");
    assertThatThrownBy(() -> new VaultKeyValidator(vault, withRequest, new MockEnvironment()).validate())
      .hasMessage("keynest.keyring.rotate-unbacked requires keynest.keyring.rotate set to a code");
    KeyringProperties requested = keyring();
    requested.setRotate("ABCDEFGHIJKLMNOP");
    requested.setRotateUnbacked("request");
    assertThatThrownBy(() -> new VaultKeyValidator(vault, requested, new MockEnvironment()).validate())
      .hasMessage("keynest.keyring.rotate-unbacked must be a code of 16 letters and digits");
    requested.setRotateUnbacked("QRSTUVWXYZ234567");
    assertThatCode(() -> new VaultKeyValidator(vault, requested, new MockEnvironment()).validate())
      .doesNotThrowAnyException();
  }

  @Test
  void backupAndRestoreNeedTheKeyringAPassphraseFileAndRunAlone() {
    VaultKeyProperties vault = properties("ab".repeat(32), false);
    KeyringProperties off = keyringOff();
    off.setBackup("/backups/keyring.knbackup");
    off.setBackupPassphraseFile("/run/secrets/passphrase");
    assertThatThrownBy(() -> new VaultKeyValidator(vault, off, new MockEnvironment()).validate())
      .hasMessage("keyring code actions require keynest.keyring.enabled=true");

    KeyringProperties noPassphrase = keyring();
    noPassphrase.setBackup("/backups/keyring.knbackup");
    assertThatThrownBy(() -> new VaultKeyValidator(vault, noPassphrase, new MockEnvironment()).validate())
      .hasMessageStartingWith(
        "keynest.keyring.backup and keynest.keyring.restore require " + "KEYNEST_KEYRING_BACKUP_PASSPHRASE_FILE");
    noPassphrase.setBackupPassphraseFile("/run/secrets/passphrase");
    assertThatCode(() -> new VaultKeyValidator(vault, noPassphrase, new MockEnvironment()).validate())
      .doesNotThrowAnyException();

    KeyringProperties restore = keyring();
    restore.setRestore("request");
    restore.setBackupPassphraseFile("/run/secrets/passphrase");
    assertThatThrownBy(() -> new VaultKeyValidator(vault, restore, new MockEnvironment()).validate())
      .hasMessageStartingWith("keynest.keyring.restore requires keynest.keyring.restore-from");
    restore.setRestoreFrom("/backups/keyring.knbackup");
    assertThatCode(() -> new VaultKeyValidator(vault, restore, new MockEnvironment()).validate())
      .doesNotThrowAnyException();
    restore.setRestore("ABCDEFGHIJKLMNOP");
    assertThatCode(() -> new VaultKeyValidator(vault, restore, new MockEnvironment()).validate())
      .doesNotThrowAnyException();
    restore.setRestore("yes");
    assertThatThrownBy(() -> new VaultKeyValidator(vault, restore, new MockEnvironment()).validate())
      .hasMessage("keynest.keyring.restore must be request or a code of 16 letters and digits");
    restore.setBackupPassphraseFile(" ");
    restore.setRestore("request");
    assertThatThrownBy(() -> new VaultKeyValidator(vault, restore, new MockEnvironment()).validate())
      .hasMessageStartingWith("keynest.keyring.backup and keynest.keyring.restore require");

    KeyringProperties fromAlone = keyring();
    fromAlone.setRestoreFrom("/backups/keyring.knbackup");
    assertThatThrownBy(() -> new VaultKeyValidator(vault, fromAlone, new MockEnvironment()).validate())
      .hasMessage("keynest.keyring.restore-from requires keynest.keyring.restore");

    for (String other : new String[]{"rotate", "backup-confirmed", "restore"}) {
      KeyringProperties together = keyring();
      together.setBackup("/backups/keyring.knbackup");
      together.setBackupPassphraseFile("/run/secrets/passphrase");
      together.setRestoreFrom("/backups/old.knbackup");
      switch (other) {
        case "rotate" -> together.setRotate("request");
        case "backup-confirmed" -> together.setBackupConfirmed("request");
        default -> together.setRestore("request");
      }
      if (!other.equals("restore"))
        together.setRestoreFrom("");
      assertThatThrownBy(() -> new VaultKeyValidator(vault, together, new MockEnvironment()).validate()).hasMessage(
        "keynest.keyring.rotate, backup-confirmed, rotate-data-keys, compromise, backup, restore and unlock-change "
          + "cannot be set together; run one per start");
    }
  }

  @Test
  void unlockSettingsNeedTheKeyringAndTheRightMode() {
    VaultKeyProperties vault = properties("ab".repeat(32), false);
    KeyringProperties off = keyringOff();
    off.setUnlock(KeyringProperties.Unlock.PASSPHRASE);
    assertThatThrownBy(() -> new VaultKeyValidator(vault, off, new MockEnvironment()).validate())
      .hasMessage("keynest.keyring.unlock settings require keynest.keyring.enabled=true");

    KeyringProperties locked = keyring();
    assertThat(locked.getUnlock()).isEqualTo(KeyringProperties.Unlock.NONE);
    locked.setUnlock(KeyringProperties.Unlock.PASSPHRASE);
    assertThatCode(() -> new VaultKeyValidator(vault, locked, new MockEnvironment()).validate())
      .doesNotThrowAnyException();
    locked.setUnlockFile("/run/secrets/unlock");
    assertThatCode(() -> new VaultKeyValidator(vault, locked, new MockEnvironment()).validate())
      .doesNotThrowAnyException();

    KeyringProperties fileOnly = keyring();
    fileOnly.setUnlockFile("/run/secrets/unlock");
    assertThatThrownBy(() -> new VaultKeyValidator(vault, fileOnly, new MockEnvironment()).validate())
      .hasMessageStartingWith("KEYNEST_KEYRING_UNLOCK_FILE (keynest.keyring.unlock-file) requires");

    KeyringProperties newFileOnly = keyring();
    newFileOnly.setNewUnlockFile("/run/secrets/new-unlock");
    assertThatThrownBy(() -> new VaultKeyValidator(vault, newFileOnly, new MockEnvironment()).validate())
      .hasMessageStartingWith("KEYNEST_KEYRING_NEW_UNLOCK_FILE (keynest.keyring.new-unlock-file) requires");

    // Locking needs the new secret; a change that stays in the default mode is refused before the start.
    KeyringProperties lock = keyring();
    lock.setUnlockChange("request");
    assertThatThrownBy(() -> new VaultKeyValidator(vault, lock, new MockEnvironment()).validate())
      .hasMessageStartingWith("keynest.keyring.unlock-change with keynest.keyring.unlock=none requires");
    lock.setNewUnlockFile("/run/secrets/new-unlock");
    assertThatCode(() -> new VaultKeyValidator(vault, lock, new MockEnvironment()).validate())
      .doesNotThrowAnyException();
    lock.setUnlockChange("yes");
    assertThatThrownBy(() -> new VaultKeyValidator(vault, lock, new MockEnvironment()).validate())
      .hasMessage("keynest.keyring.unlock-change must be request or a code of 16 letters and digits");

    // Unlocking needs no new file; the change runs alone.
    KeyringProperties unlock = keyring();
    unlock.setUnlock(KeyringProperties.Unlock.PASSPHRASE);
    unlock.setUnlockChange("ABCDEFGHIJKLMNOP");
    assertThatCode(() -> new VaultKeyValidator(vault, unlock, new MockEnvironment()).validate())
      .doesNotThrowAnyException();
    unlock.setRotate("request");
    assertThatThrownBy(() -> new VaultKeyValidator(vault, unlock, new MockEnvironment()).validate())
      .hasMessageContaining("cannot be set together");
  }

  @Test
  void retiredRetentionMustNotBeNegative() {
    VaultKeyProperties vault = properties("ab".repeat(32), false);
    KeyringProperties keyring = keyringOff();
    assertThat(keyring.getRetiredRetention()).isEqualTo(java.time.Duration.ofDays(365));
    keyring.setRetiredRetention(java.time.Duration.ofSeconds(-1));
    assertThatThrownBy(() -> new VaultKeyValidator(vault, keyring, new MockEnvironment()).validate())
      .hasMessage("keynest.keyring.retired-retention must not be negative");
    keyring.setRetiredRetention(java.time.Duration.ZERO);
    assertThatCode(() -> new VaultKeyValidator(vault, keyring, new MockEnvironment()).validate())
      .doesNotThrowAnyException();
  }

  @Test
  void backupWarningWindowIsBetweenOneDayAndAYear() {
    VaultKeyProperties vault = properties("ab".repeat(32), false);
    KeyringProperties keyring = keyringOff();
    assertThat(keyring.getBackupWarningAfter()).isEqualTo(java.time.Duration.ofDays(30));
    for (java.time.Duration bad : new java.time.Duration[]{null, java.time.Duration.ofHours(23),
      java.time.Duration.ofDays(366)}) {
      keyring.setBackupWarningAfter(bad);
      assertThatThrownBy(() -> new VaultKeyValidator(vault, keyring, new MockEnvironment()).validate())
        .hasMessage("keynest.keyring.backup-warning-after must be between 1d and 365d");
    }
    for (java.time.Duration good : new java.time.Duration[]{java.time.Duration.ofDays(1),
      java.time.Duration.ofDays(365)}) {
      keyring.setBackupWarningAfter(good);
      assertThatCode(() -> new VaultKeyValidator(vault, keyring, new MockEnvironment()).validate())
        .doesNotThrowAnyException();
    }
  }

  private static KeyringProperties keyring() {
    KeyringProperties keyring = keyringOff();
    keyring.setEnabled(true);
    return keyring;
  }

  @Test
  void theKeyringIsOnByDefault() {
    // ADR-0026 §2: keynest.keyring.enabled defaults to true; application.properties and the Docker profile agree.
    assertThat(new KeyringProperties().isEnabled()).isTrue();
  }

  /** The keyring switched off, as most cases here assume; the ones about the keyring turn it on again. */
  private static KeyringProperties keyringOff() {
    KeyringProperties keyring = new KeyringProperties();
    keyring.setEnabled(false);
    return keyring;
  }

  private static VaultKeyValidator validator(VaultKeyProperties properties) {
    return new VaultKeyValidator(properties, keyringOff(), new MockEnvironment());
  }

  private static VaultKeyProperties properties(String keyHex, boolean allowDemoKey) {
    VaultKeyProperties properties = new VaultKeyProperties();
    properties.setKeyHex(keyHex);
    properties.setKeyId("test-vault-key");
    properties.setAllowDemoKey(allowDemoKey);
    return properties;
  }
}
