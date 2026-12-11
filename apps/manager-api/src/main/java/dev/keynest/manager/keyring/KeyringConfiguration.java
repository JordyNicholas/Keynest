package dev.keynest.manager.keyring;

import dev.keynest.manager.config.KeyringProperties;
import dev.keynest.manager.config.StateDirectoryProperties;
import dev.keynest.manager.config.VaultKeyProperties;
import dev.keynest.manager.config.VaultKeyValidator;
import dev.keynest.manager.state.StateDirectory;
import dev.keynest.manager.state.StateDirectoryLocation;
import dev.keynest.seal.KeynestSeal;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.jdbc.core.JdbcTemplate;

import java.security.SecureRandom;
import java.time.Clock;
import java.util.Arrays;
import java.util.HexFormat;

/** Opens the keyring at startup, or records that it is off (ADR-0026 §2). */
@Configuration(proxyBeanMethods = false)
class KeyringConfiguration {

  private static final Logger LOG = LoggerFactory.getLogger(KeyringConfiguration.class);

  /**
   * Runs after {@link VaultKeyValidator} and Flyway, so the configured key is already checked and the vault table
   * exists. Nothing secret is logged: only whether the keyring is on, and where its file lives.
   */
  @Bean(destroyMethod = "close")
  KeyringRuntime keyringRuntime(KeyringProperties keyringProperties, StateDirectoryProperties stateProperties,
    VaultKeyProperties vaultProperties, VaultKeyValidator validated, Environment environment, JdbcTemplate jdbc) {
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
    try {
      var inputs = new KeyringBootstrap.Inputs(vaultProperties.getKeyHex(), vaultProperties.getKeyId(),
        vaultProperties.isAllowDemoKey(), environment.acceptsProfiles(Profiles.of("prod", "production")), inventory);
      KeyringBootstrap.Result opened = KeyringBootstrap.open(directory, inputs, new SecureRandom(), Clock.systemUTC());
      if (directory.temporary())
        LOG.info("Keyring created in a temporary state directory for the in-memory database: {}", opened.file());
      else if (opened.created())
        LOG.warn("Keyring created at {}. Keep the Keynest state directory on a persistent volume and back it up: "
          + "without this file the vault cannot be opened.", opened.file());
      else
        LOG.info("Keyring loaded from {}.", opened.file());
      if (!inputs.environmentKeySet())
        LOG.info("KEYNEST_VAULT_KEY_HEX is not set; the legacy vault key comes from the keyring.");
      // ADR-0026 §4: per-user data keys once no stored item uses the legacy key, so from the start on a new
      // installation. An upgraded installation keeps the legacy key until its items are migrated. Once data keys are
      // in use, writes never go back to the legacy key: rows are never downgraded, whatever the stored rows say.
      boolean dataKeyWrites = inventory.dataKeysInUse() || inventory.legacyEnvelopes() == 0;
      if (inventory.dataKeysInUse() && inventory.legacyEnvelopes() > 0)
        LOG.warn("{} vault items are not under a per-user data key. New items still use per-user data keys.",
          inventory.legacyEnvelopes());
      if (dataKeyWrites)
        LOG.info("New vault items are sealed with per-user data keys, always as Seal v2.");
      else
        LOG.info("Stored vault items use the legacy key, so new items keep using it until they are migrated.");
      return KeyringRuntime.on(directory, opened, dataKeyWrites);
    } catch (RuntimeException e) {
      directory.close();
      throw e;
    }
  }

  /** The key chooser the vault seals and opens items with. */
  @Bean(destroyMethod = "close")
  VaultKeys vaultKeys(KeyringRuntime runtime, KeyringProperties keyringProperties, KeynestSeal seal,
    JdbcTemplate jdbc) {
    if (!runtime.enabled())
      return VaultKeys.off(runtime.legacyKey().orElseThrow());
    KeyringProperties.Cache cache = keyringProperties.getCache();
    return VaultKeys.on(runtime.keyring().orElseThrow(), runtime.legacyKey(), runtime.dataKeyWrites(),
      new UserDataKeyStore(jdbc), new DataKeyWrapping(seal),
      new DataKeyCache(cache.getMaxEntries(), cache.getIdleTimeout(), Clock.systemUTC()), new SecureRandom(),
      Clock.systemUTC(), VaultKeys.ENCRYPTION_THRESHOLD);
  }
}
