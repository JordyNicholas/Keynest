package dev.keynest.manager.keyring;

import dev.keynest.manager.config.KeyringProperties;
import dev.keynest.manager.config.StateDirectoryProperties;
import dev.keynest.manager.config.VaultKeyProperties;
import dev.keynest.manager.config.VaultKeyValidator;
import dev.keynest.manager.state.StateDirectory;
import dev.keynest.manager.state.StateDirectoryLocation;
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
    if (!keyringProperties.isEnabled()) {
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
      Long rows = jdbc.queryForObject("SELECT COUNT(*) FROM vault_items", Long.class);
      var inputs = new KeyringBootstrap.Inputs(vaultProperties.getKeyHex(), vaultProperties.getKeyId(),
        vaultProperties.isAllowDemoKey(), environment.acceptsProfiles(Profiles.of("prod", "production")),
        rows == null ? 0 : rows);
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
      return KeyringRuntime.on(directory, opened);
    } catch (RuntimeException e) {
      directory.close();
      throw e;
    }
  }

  @Bean
  LegacyVaultKey legacyVaultKey(KeyringRuntime runtime) {
    return runtime.legacyKey();
  }
}
