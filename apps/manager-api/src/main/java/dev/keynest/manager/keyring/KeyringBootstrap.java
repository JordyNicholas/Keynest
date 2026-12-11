package dev.keynest.manager.keyring;

import dev.keynest.manager.config.VaultKeyProperties;
import dev.keynest.manager.state.StateDirectory;

import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Clock;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Optional;

/**
 * Opens or creates the keyring file at startup (ADR-0026 §2 and §4). Every refusal is an {@link IllegalStateException}
 * or {@link KeyringFileException} with a fixed message that carries no key material.
 *
 * <p>
 * This first slice keeps writing items with the legacy key, so the keyring must hold one: the environment key is
 * required on the first start, and is imported as the legacy key. Per-user data keys lift that requirement.
 */
final class KeyringBootstrap {

  private static final String DEMO_KEY_REFUSED = "keyring refused: it contains the documented demo vault key, which this configuration forbids";

  /**
   * What startup knows besides the state directory.
   *
   * @param environmentKeyHex  {@code keynest.vault.key-hex}; blank when the operator removed it
   * @param environmentKeyId   {@code keynest.vault.key-id}
   * @param demoKeyAllowed     {@code keynest.vault.allow-demo-key}
   * @param productionProfile  whether {@code prod} or {@code production} is active
   * @param vaultItemRows      the number of vault rows
   */
  record Inputs(String environmentKeyHex, String environmentKeyId, boolean demoKeyAllowed, boolean productionProfile,
    long vaultItemRows) {

    boolean environmentKeySet() {
      return environmentKeyHex != null && !environmentKeyHex.isBlank();
    }
  }

  /** The opened keyring, where it lives and whether this start created it. */
  record Result(KeyringFile keyring, Path file, boolean created) {
  }

  private KeyringBootstrap() {
  }

  static Result open(StateDirectory directory, Inputs inputs, SecureRandom random, Clock clock) {
    Objects.requireNonNull(directory, "directory");
    Objects.requireNonNull(inputs, "inputs");
    Path file = directory.subdirectory(KeyringFile.DIRECTORY).resolve(KeyringFile.FILE_NAME);
    byte[] existing = directory.read(file, KeyringFile.MAX_FILE_BYTES);
    boolean created = existing == null;
    KeyringFile keyring;
    if (created) {
      keyring = create(directory, file, inputs, random, clock);
    } else {
      try {
        keyring = KeyringFile.decode(existing);
      } finally {
        Arrays.fill(existing, (byte) 0);
      }
    }
    try {
      checkDemoKey(keyring, inputs);
      checkEnvironmentKey(keyring, inputs);
      if (keyring.legacy().isEmpty())
        throw new IllegalStateException(
          "keyring refused: this version writes items with the legacy key, and the keyring has none");
      return new Result(keyring, file, created);
    } catch (RuntimeException e) {
      keyring.destroy();
      throw e;
    }
  }

  private static KeyringFile create(StateDirectory directory, Path file, Inputs inputs, SecureRandom random,
    Clock clock) {
    // ADR-0026 §2: vault rows with no keyring file and no environment key fail closed.
    if (!inputs.environmentKeySet() && inputs.vaultItemRows() > 0)
      throw new IllegalStateException("keyring refused: vault items exist but there is no keyring file and no "
        + "KEYNEST_VAULT_KEY_HEX; restore the keyring backup");
    if (!inputs.environmentKeySet())
      throw new IllegalStateException(
        "keyring refused: this version needs KEYNEST_VAULT_KEY_HEX on the first start, to import as the legacy key");
    String keyId = inputs.environmentKeyId();
    if (keyId != null && KeyringKeyIds.collidesWithKeyringPrefix(keyId))
      throw new IllegalStateException("keyring refused: keynest.vault.key-id must not start with mk: or dk:");
    if (!KeyringFile.validLegacyKeyId(keyId))
      throw new IllegalStateException(
        "keyring refused: keynest.vault.key-id must be 1 to 255 UTF-8 bytes without NUL to import it");
    boolean demo = isDemoKey(inputs);
    // Refuse before writing, so a keyring this configuration forbids is never persisted.
    if (demo && (inputs.productionProfile() || !inputs.demoKeyAllowed()))
      throw new IllegalStateException(DEMO_KEY_REFUSED);
    byte[] key = environmentKey(inputs);
    KeyringFile keyring;
    try {
      keyring = KeyringFile.generate(random, clock.instant(), new KeyringFile.LegacyImport(keyId, key, demo));
    } finally {
      Arrays.fill(key, (byte) 0);
    }
    byte[] encoded = keyring.encode();
    try {
      directory.writeAtomically(file, encoded);
      byte[] written = directory.read(file, KeyringFile.MAX_FILE_BYTES);
      if (written == null || !Arrays.equals(written, encoded))
        throw new IllegalStateException("keyring refused: the new keyring file did not read back unchanged");
      Arrays.fill(written, (byte) 0);
    } catch (RuntimeException e) {
      keyring.destroy();
      throw e;
    } finally {
      Arrays.fill(encoded, (byte) 0);
    }
    return keyring;
  }

  private static void checkDemoKey(KeyringFile keyring, Inputs inputs) {
    if (keyring.containsDemoKey() && (inputs.productionProfile() || !inputs.demoKeyAllowed()))
      throw new IllegalStateException(DEMO_KEY_REFUSED);
  }

  /**
   * After the import the keyring copy is the one used. A still-set environment key must match it exactly, so a changed
   * key is never used by mistake; a removed one is fine (ADR-0026 §2).
   */
  private static void checkEnvironmentKey(KeyringFile keyring, Inputs inputs) {
    if (!inputs.environmentKeySet())
      return;
    Optional<MasterKey> legacy = keyring.legacy();
    if (legacy.isEmpty())
      throw new IllegalStateException(
        "keyring refused: KEYNEST_VAULT_KEY_HEX is set but the keyring has no legacy key; remove the variable");
    byte[] key = environmentKey(inputs);
    try {
      if (!legacy.get().keyEquals(key) || !legacy.get().id().equals(inputs.environmentKeyId()))
        throw new IllegalStateException("keyring refused: KEYNEST_VAULT_KEY_HEX or KEYNEST_VAULT_KEY_ID does not "
          + "match the legacy key in the keyring; restore the original values or remove both variables");
    } finally {
      Arrays.fill(key, (byte) 0);
    }
  }

  private static byte[] environmentKey(Inputs inputs) {
    byte[] key;
    try {
      key = HexFormat.of().parseHex(inputs.environmentKeyHex().strip());
    } catch (IllegalArgumentException e) {
      throw new IllegalStateException("keynest.vault.key-hex must be valid hexadecimal");
    }
    if (key.length != MasterKey.KEY_LENGTH) {
      Arrays.fill(key, (byte) 0);
      throw new IllegalStateException("keynest.vault.key-hex must decode to 32 bytes");
    }
    return key;
  }

  private static boolean isDemoKey(Inputs inputs) {
    return VaultKeyProperties.DEMO_KEY_HEX.equalsIgnoreCase(inputs.environmentKeyHex().strip());
  }
}
