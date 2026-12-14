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
 * The keyring must hold a legacy key only while stored items still use it. A new installation can therefore start
 * without {@code KEYNEST_VAULT_KEY_HEX}: its keyring has master keys only, and every item is sealed with a per-user data
 * key. When per-user data keys are in use, a missing keyring file fails closed even with the environment key set.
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
   * @param inventory          what the stored items and data keys refer to
   */
  record Inputs(String environmentKeyHex, String environmentKeyId, boolean demoKeyAllowed, boolean productionProfile,
    VaultEnvelopeInventory inventory) {

    Inputs {
      Objects.requireNonNull(inventory, "inventory");
    }

    /** A vault of {@code legacyRows} items under the legacy key and no data keys. */
    Inputs(String environmentKeyHex, String environmentKeyId, boolean demoKeyAllowed, boolean productionProfile,
      long legacyRows) {
      this(environmentKeyHex, environmentKeyId, demoKeyAllowed, productionProfile,
        new VaultEnvelopeInventory(legacyRows, 0, legacyRows, 0));
    }

    long vaultItemRows() {
      return inventory.rows();
    }

    boolean environmentKeySet() {
      return environmentKeyHex != null && !environmentKeyHex.isBlank();
    }
  }

  /** The opened keyring, where it lives and whether this start created it. */
  record Result(KeyringFile keyring, Path file, boolean created) {
  }

  private KeyringBootstrap() {
  }

  /** Opens the keyring file in the default mode. */
  static Result open(StateDirectory directory, Inputs inputs, SecureRandom random, Clock clock) {
    return open(directory, KeyringFileCodec.plain(), inputs, random, clock);
  }

  /** Opens the keyring file in {@code codec}'s mode, or creates it in that mode (ADR-0026 §2). */
  static Result open(StateDirectory directory, KeyringFileCodec codec, Inputs inputs, SecureRandom random,
    Clock clock) {
    Objects.requireNonNull(directory, "directory");
    Objects.requireNonNull(codec, "codec");
    Objects.requireNonNull(inputs, "inputs");
    Path file = directory.subdirectory(KeyringFile.DIRECTORY).resolve(KeyringFile.FILE_NAME);
    byte[] existing = directory.read(file, KeyringBackupFile.MAX_FILE_BYTES);
    boolean created = existing == null;
    KeyringFile keyring;
    if (created) {
      keyring = create(directory, codec, file, inputs, random, clock);
    } else {
      try {
        keyring = codec.decode(existing);
      } finally {
        Arrays.fill(existing, (byte) 0);
      }
    }
    try {
      check(keyring, inputs);
      return new Result(keyring, file, created);
    } catch (RuntimeException e) {
      keyring.destroy();
      throw e;
    }
  }

  /**
   * The checks every keyring passes before use: the demo key, the environment key, and a key for every stored item and
   * data key. A restore runs them before it writes the merged keyring.
   */
  static void check(KeyringFile keyring, Inputs inputs) {
    checkDemoKey(keyring, inputs);
    checkEnvironmentKey(keyring, inputs);
    if (keyring.legacy().isEmpty() && inputs.inventory().legacyEnvelopes() > 0)
      throw new IllegalStateException(
        "keyring refused: vault items use the legacy key, and the keyring has none; restore the keyring backup");
    checkWrappingKeys(keyring, inputs);
  }

  private static KeyringFile create(StateDirectory directory, KeyringFileCodec codec, Path file, Inputs inputs,
    SecureRandom random, Clock clock) {
    // ADR-0026 §2: items under per-user data keys can only be opened with this keyring's master keys. The environment
    // key cannot replace a lost keyring file, so its absence fails closed whatever else is configured.
    if (inputs.inventory().dataKeysInUse())
      throw new IllegalStateException(
        "keyring refused: per-user data keys exist but there is no keyring file; restore the keyring backup");
    // ADR-0026 §2: vault rows with no keyring file and no environment key fail closed.
    if (!inputs.environmentKeySet() && inputs.vaultItemRows() > 0)
      throw new IllegalStateException("keyring refused: vault items exist but there is no keyring file and no "
        + "KEYNEST_VAULT_KEY_HEX; restore the keyring backup");
    KeyringFile keyring = inputs.environmentKeySet()
      ? generateWithLegacyKey(inputs, random, clock)
      : KeyringFile.generate(random, clock.instant(), null);
    try {
      write(directory, file, keyring, codec);
    } catch (RuntimeException e) {
      keyring.destroy();
      throw e;
    }
    return keyring;
  }

  /** Replaces the keyring file atomically in the default mode and checks that it reads back unchanged. */
  static void write(StateDirectory directory, Path file, KeyringFile keyring) {
    write(directory, file, keyring, KeyringFileCodec.plain());
  }

  /** Replaces the keyring file atomically in {@code codec}'s mode and checks that it reads back unchanged. */
  static void write(StateDirectory directory, Path file, KeyringFile keyring, KeyringFileCodec codec) {
    byte[] encoded = codec.encode(keyring);
    try {
      directory.writeAtomically(file, encoded);
      byte[] written = directory.read(file, KeyringBackupFile.MAX_FILE_BYTES);
      if (written == null || !Arrays.equals(written, encoded)) {
        if (written != null)
          Arrays.fill(written, (byte) 0);
        throw new IllegalStateException("keyring refused: the keyring file did not read back unchanged");
      }
      Arrays.fill(written, (byte) 0);
    } finally {
      Arrays.fill(encoded, (byte) 0);
    }
  }

  private static KeyringFile generateWithLegacyKey(Inputs inputs, SecureRandom random, Clock clock) {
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
    try {
      return KeyringFile.generate(random, clock.instant(), new KeyringFile.LegacyImport(keyId, key, demo));
    } finally {
      Arrays.fill(key, (byte) 0);
    }
  }

  /**
   * ADR-0026 §2: every stored data key must be wrapped with a master key this keyring can unwrap with. A different
   * keyring (a wrong backup restored) would otherwise fail every existing user's reads while new users got keys under
   * it, mixing two keyrings in one vault.
   */
  private static void checkWrappingKeys(KeyringFile keyring, Inputs inputs) {
    for (String keyId : inputs.inventory().wrappingKeyIds())
      if (!VaultKeys.canUnwrapWith(keyring, keyId))
        throw new IllegalStateException("keyring refused: stored data keys are wrapped with a master key this "
          + "keyring does not have; restore the keyring backup that belongs to this database");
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
