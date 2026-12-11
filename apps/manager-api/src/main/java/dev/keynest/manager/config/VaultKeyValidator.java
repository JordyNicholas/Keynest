package dev.keynest.manager.config;

import jakarta.annotation.PostConstruct;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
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
    if (keyring.legacyRefused()) {
      if (!keyring.isEnabled())
        throw new IllegalStateException("keynest.keyring.legacy-floor=refuse requires keynest.keyring.enabled=true");
      if (properties.getSealFloor() != VaultKeyProperties.SealWriteFormat.V2)
        throw new IllegalStateException(
          "keynest.keyring.legacy-floor=refuse requires keynest.vault.seal-floor=v2; raise the Seal floor first");
    }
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
