package dev.keynest.manager.keyring;

import dev.keynest.manager.anchor.AnchorResigning;
import dev.keynest.manager.config.KeyringProperties;
import dev.keynest.manager.instance.InstallationClaim;
import dev.keynest.manager.config.StateDirectoryProperties;
import dev.keynest.manager.config.VaultKeyProperties;
import dev.keynest.manager.config.VaultKeyValidator;
import dev.keynest.manager.state.StateDirectory;
import dev.keynest.manager.state.StateDirectoryLocation;
import dev.keynest.seal.KeynestSeal;
import dev.keynest.manager.security.SecurityEventLogger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Files;
import java.security.SecureRandom;
import java.time.Clock;
import java.util.Arrays;
import java.util.HexFormat;

/** Opens the keyring at startup, or records that it is off (ADR-0026 §2). */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
class KeyringConfiguration {

  private static final Logger LOG = LoggerFactory.getLogger(KeyringConfiguration.class);

  /**
   * Runs after {@link VaultKeyValidator} and Flyway, so the configured key is already checked and the vault table
   * exists. Nothing secret is logged: only whether the keyring is on, and where its file lives.
   */
  @Bean(destroyMethod = "close")
  KeyringRuntime keyringRuntime(KeyringProperties keyringProperties, StateDirectoryProperties stateProperties,
    VaultKeyProperties vaultProperties, VaultKeyValidator validated, Environment environment, JdbcTemplate jdbc,
    KeynestSeal seal, PlatformTransactionManager transactionManager, ObjectProvider<InstallationClaim> claim) {
    // ADR-0027 §8: with the keyring on, take the installation claim before the keyring opens.
    InstallationClaim held = claim.getIfAvailable();
    VaultEnvelopeInventory inventory = VaultEnvelopeInventory.read(jdbc);
    if (!keyringProperties.isEnabled()) {
      // ADR-0026 §2: items under per-user data keys open only with the keyring's master keys.
      if (inventory.dataKeysInUse())
        throw new IllegalStateException("keyring refused: per-user data keys are in use, so the keyring cannot be "
          + "switched off; set keynest.keyring.enabled=true");
      LOG.info("Keyring is off (keynest.keyring.enabled=false): the vault key lives only in KEYNEST_VAULT_KEY_HEX.");
      byte[] key = HexFormat.of().parseHex(vaultProperties.getKeyHex());
      try {
        return KeyringRuntime.off(new LegacyVaultKey(vaultProperties.getKeyId(), key));
      } finally {
        Arrays.fill(key, (byte) 0);
      }
    }
    StateDirectoryLocation location = StateDirectoryLocation.resolve(stateProperties.getStateDir(),
      environment.getProperty("spring.datasource.url"), System.getProperty("user.home"));
    StateDirectory directory = StateDirectory.open(location);
    KeyringFileCodec codec = KeyringFileCodec.plain();
    try {
      // ADR-0033 §5 (T05): a legacy floor Manager raised at an earlier start counts like the operator's setting.
      boolean recordedLegacy = vaultProperties.isAutomaticFloors() && VaultFloorRecord.read(directory).legacy();
      boolean legacyRefused = keyringProperties.legacyRefused() || recordedLegacy;
      // ADR-0026 §4: the legacy floor refuses startup while any stored item still uses the legacy key.
      if (legacyRefused && inventory.legacyEnvelopes() > 0)
        throw new IllegalStateException((keyringProperties.legacyRefused()
          ? "keynest.keyring.legacy-floor=refuse refused: "
          : "the legacy floor Manager raised (recorded in " + VaultFloorRecord.FILE
            + " in the state directory) refused " + "startup: ")
          + inventory.legacyEnvelopes() + " vault items or second-factor secrets still use the legacy key; "
          + (keyringProperties.legacyRefused()
            ? "finish the migration with keynest.keyring.migration.enabled=true first"
            : "the database holds rows from before the migration. If it was restored on purpose, start with "
              + "keynest.vault.automatic-floors=false and run the migration again; see Floors in "
              + "docs/operators/seal-format.md"));
      // With the floor raised the environment key is not read, so it can be removed (ADR-0026 §4).
      String environmentKey = legacyRefused ? "" : vaultProperties.getKeyHex();
      String environmentKeyId = legacyRefused ? null : vaultProperties.getKeyId();
      var inputs = new KeyringBootstrap.Inputs(environmentKey, environmentKeyId, vaultProperties.isAllowDemoKey(),
        environment.acceptsProfiles(Profiles.of("prod", "production")), inventory);
      var backups = new KeyringBackups(directory, new KeyringBackupFile(seal, KeyringBackupFile.ARGON2ID),
        new SecureRandom(), Clock.systemUTC());
      // ADR-0026 §2: unlock at startup. The secret derives one key and is cleared; the key stays until shutdown.
      var unlockFormat = new KeyringBackupFile(seal, KeyringBackupFile.ARGON2ID, KeyringBackupFile.UNLOCK);
      codec = KeyringUnlockSecret.current(keyringProperties, unlockFormat, new SecureRandom(),
        KeyringUnlockSecret.terminal());
      // ADR-0026 §5: a restore runs before the keyring is opened, so it also works when the keyring file was lost.
      if (!blank(keyringProperties.getRestore()))
        backups.restore(keyringProperties.getRestore(), keyringProperties.getRestoreFrom(),
          keyringProperties.getBackupPassphraseFile(), inputs, codec);
      KeyringBootstrap.Result opened = KeyringBootstrap.open(directory, codec, inputs, new SecureRandom(),
        Clock.systemUTC());
      if (directory.temporary())
        LOG.info("Keyring created in a temporary state directory for the in-memory database: {}", opened.file());
      else if (opened.created())
        LOG.warn("Keyring created at {}. Keep the Keynest state directory on a persistent volume and back it up: "
          + "without this file the vault cannot be opened.", opened.file());
      else
        LOG.info("Keyring loaded from {}.", opened.file());
      // ADR-0026 §3: stale codes, re-wrapping, retirement and retention, then at most one operator action.
      // ADR-0027 §8: the startup sweep and retirement commit only while the fence is this instance's.
      TransactionTemplate transactions = InstallationClaim.fenced(held, transactionManager);
      var operations = new KeyringOperations(directory, opened.file(),
        new MasterKeySweep(jdbc, transactions, new DataKeyWrapping(seal)),
        KeyringOperations.DataKeyRotation.of(new UserDataKeyStore(jdbc), transactions), new SecureRandom(),
        Clock.systemUTC())
        // ADR-0026 §3 steps 3 and 4: the anchor has not loaded its logs yet, so the keyring re-signs the files itself.
        .withAnchor(vaultProperties.getAnchor().requested() ? AnchorSteps.atStartup(directory) : AnchorSteps.OFF)
        .withCodec(codec);
      KeyringFile keyring = operations.run(opened.keyring(),
        new KeyringOperations.Settings(keyringProperties.getRotate(), keyringProperties.getRotateUnbacked(),
          keyringProperties.getBackupConfirmed(), keyringProperties.getRotateDataKeys(), keyringProperties.getScope(),
          keyringProperties.getCompromise(), keyringProperties.getRetiredRetention()));
      opened = new KeyringBootstrap.Result(keyring, opened.file(), opened.created());
      if (!blank(keyringProperties.getUnlockChange())) {
        // ADR-0026 §2: the change rewrites the file and always stops the start, so the keyring is cleared here.
        try (
          KeyringFileCodec target = KeyringUnlockSecret.target(keyringProperties, unlockFormat, new SecureRandom())) {
          new KeyringUnlockChange(directory, opened.file(), new SecureRandom()).run(keyring, codec,
            keyringProperties.getUnlockChange(), target);
        } finally {
          keyring.destroy();
        }
      }
      if (!blank(keyringProperties.getBackup())) {
        try {
          backups.backup(keyring, keyringProperties.getBackup(), keyringProperties.getBackupPassphraseFile());
        } finally {
          keyring.destroy();
        }
      }
      if (legacyRefused)
        LOG.info("The legacy floor is raised: items under the legacy key are refused, and KEYNEST_VAULT_KEY_HEX is "
          + "not read.");
      else if (!inputs.environmentKeySet())
        LOG.info("KEYNEST_VAULT_KEY_HEX is not set; the legacy vault key comes from the keyring.");
      // ADR-0026 §4: per-user data keys once no stored item uses the legacy key, so from the start on a new
      // installation. An upgraded installation keeps the legacy key until its items are migrated. Once data keys are
      // in use, writes never go back to the legacy key: rows are never downgraded, whatever the stored rows say.
      boolean migration = keyringProperties.getMigration().isEnabled();
      if (migration && inventory.legacyEnvelopes() > 0) {
        // The migration's pending set comes from vault_items.data_key_sealed; a row marked as on a data key whose
        // envelope uses the legacy key (a database writer, a mixed restore) is put back into it.
        int repaired = VaultEnvelopeInventory.clearStaleDataKeyMarks(jdbc);
        if (repaired > 0)
          LOG.warn("{} vault items were recorded as on a data key but use the legacy key; the migration moves them.",
            repaired);
      }
      boolean dataKeyWrites = migration || inventory.dataKeysInUse() || inventory.legacyEnvelopes() == 0;
      if (!migration && inventory.dataKeysInUse() && inventory.legacyEnvelopes() > 0)
        LOG.warn("{} vault items are not under a per-user data key. New items still use per-user data keys.",
          inventory.legacyEnvelopes());
      if (migration && inventory.legacyEnvelopes() > 0)
        LOG.info("Keyring migration is on: new vault items are sealed with per-user data keys, and the Seal migration "
          + "moves {} stored items to them in batches.", inventory.legacyEnvelopes());
      else if (dataKeyWrites)
        LOG.info("New vault items are sealed with per-user data keys, always as Seal v2.");
      else
        LOG.info("Stored vault items use the legacy key, so new items keep using it until they are migrated.");
      if (codec.mode() == KeyringFileCodec.Mode.PASSPHRASE)
        LOG.info("The keyring file is locked with an unlock secret (keynest.keyring.unlock=passphrase).");
      return KeyringRuntime.on(directory, opened, dataKeyWrites, legacyRefused, codec);
    } catch (RuntimeException e) {
      codec.close();
      directory.close();
      throw e;
    }
  }

  private static boolean blank(String value) {
    return value == null || value.isBlank();
  }

  /** The key of the shared limits' keyed digests (ADR-0027 §3), derived from the keyring or the environment key. */
  @Bean(destroyMethod = "close")
  LimitsKey limitsKey(KeyringRuntime runtime) {
    return LimitsKey.of(runtime);
  }

  /** The key chooser the vault seals and opens items with. */
  @Bean(destroyMethod = "close")
  VaultKeys vaultKeys(KeyringRuntime runtime, KeyringProperties keyringProperties, KeynestSeal seal,
    JdbcTemplate jdbc) {
    if (!runtime.enabled())
      return VaultKeys.off(runtime.legacyKey().orElseThrow());
    KeyringProperties.Cache cache = keyringProperties.getCache();
    VaultKeys keys = VaultKeys.on(runtime.holder().orElseThrow(), runtime.legacyKey(), runtime.dataKeyWrites(),
      new UserDataKeyStore(jdbc), new DataKeyWrapping(seal),
      new DataKeyCache(cache.getMaxEntries(), cache.getIdleTimeout(), Clock.systemUTC()), new SecureRandom(),
      Clock.systemUTC(), VaultKeys.ENCRYPTION_THRESHOLD);
    return runtime.legacyRefused() ? keys.refuseLegacy() : keys;
  }

  /**
   * The floors in force (ADR-0033 §5, T05). With the keyring on, Manager raises each floor once no stored row is below
   * it and records it in the state directory, unless {@code keynest.vault.automatic-floors=false}.
   */
  @Bean
  VaultFloors vaultFloors(KeyringRuntime runtime, VaultKeyProperties vaultProperties,
    KeyringProperties keyringProperties, JdbcTemplate jdbc) {
    VaultFloors.removeMetadataFloorIfPlain(runtime, vaultProperties);
    if (runtime.enabled() && !vaultProperties.isAutomaticFloors()
      && (Files.exists(VaultFloorRecord.file(runtime.stateDirectory().orElseThrow()))
        || Files.exists(VaultMetadataFloorRecord.file(runtime.stateDirectory().orElseThrow()))))
      LOG.warn(
        "keynest.vault.automatic-floors=false: the floors Manager raised and recorded in {} and {} are ignored. "
          + "Remove the setting once the restore and the migration are done.",
        VaultFloorRecord.FILE, VaultMetadataFloorRecord.FILE);
    if (!runtime.enabled() || !vaultProperties.isAutomaticFloors())
      return VaultFloors.configured(vaultProperties, keyringProperties);
    return VaultFloors.automatic(runtime, vaultProperties, jdbc);
  }

  /**
   * ADR-0033 §5, T12: warns at startup, and in {@code /actuator/health/backup}, when no backup of the state directory
   * has been confirmed within {@code keynest.keyring.backup-warning-after}.
   */
  @Bean
  KeyringBackupReminder keyringBackupHealthIndicator(KeyringRuntime runtime, KeyringProperties keyringProperties) {
    KeyringBackupReminder reminder = new KeyringBackupReminder(runtime, Clock.systemUTC(),
      keyringProperties.getBackupWarningAfter());
    reminder.check();
    return reminder;
  }

  /**
   * ADR-0026 §3: the scheduled master key rotation, whenever the keyring is on. {@code keynest.keyring.rotation.cron=-}
   * leaves it unscheduled.
   */
  @Bean
  @ConditionalOnProperty(prefix = "keynest.keyring", name = "enabled", havingValue = "true", matchIfMissing = true)
  KeyringScheduledRotation keyringScheduledRotation(KeyringRuntime runtime, KeyringJobLock jobs,
    SecurityEventLogger events, JdbcTemplate jdbc, KeynestSeal seal, PlatformTransactionManager transactionManager,
    VaultKeyProperties vaultProperties, ObjectProvider<AnchorResigning> anchor,
    ObjectProvider<InstallationClaim> claim) {
    KeyringHolder holder = runtime.holder()
      .orElseThrow(() -> new IllegalStateException("scheduled rotation needs the keyring"));
    var operations = KeyringOperations
      .running(runtime.stateDirectory().orElseThrow(), runtime.keyringFile().orElseThrow(), runtime.codec(), holder,
        new MasterKeySweep(jdbc, InstallationClaim.fenced(claim.getIfAvailable(), transactionManager),
          new DataKeyWrapping(seal)),
        new SecureRandom(), Clock.systemUTC())
      // ADR-0026 §3 steps 3 and 4: the running anchor re-signs the logs it holds once the rotated keyring is in use.
      .withAnchor(vaultProperties.getAnchor().requested() ? AnchorSteps.running(anchor::getObject) : AnchorSteps.OFF);
    return new KeyringScheduledRotation(holder, operations, jobs, events, KeyringScheduledRotation.JOB_WAIT);
  }
}
