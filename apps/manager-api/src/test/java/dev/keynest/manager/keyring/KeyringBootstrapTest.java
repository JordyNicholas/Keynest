package dev.keynest.manager.keyring;

import dev.keynest.manager.config.VaultKeyProperties;
import dev.keynest.manager.state.StateDirectory;
import dev.keynest.manager.state.StateDirectoryLocation;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class KeyringBootstrapTest {

  private static final String KEY_HEX = "ab".repeat(32);
  private static final String OTHER_KEY_HEX = "cd".repeat(32);
  private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-11T20:00:00Z"), ZoneOffset.UTC);

  @TempDir
  Path temp;
  private Path state;
  private StateDirectory directory;

  @BeforeEach
  void openStateDirectory() throws IOException {
    state = Files.createDirectory(temp.resolve("state"));
    Files.setPosixFilePermissions(state, PosixFilePermissions.fromString("rwx------"));
    directory = StateDirectory.open(new StateDirectoryLocation(state, false));
  }

  @AfterEach
  void closeStateDirectory() {
    directory.close();
  }

  @Test
  void aNewInstallationCreatesTheKeyringAndImportsTheEnvironmentKey() throws IOException {
    KeyringBootstrap.Result result = open(inputs(KEY_HEX, "vault-v1", 0));

    assertThat(result.created()).isTrue();
    assertThat(result.file()).isEqualTo(state.toRealPath().resolve("keyring/keyring.v1"));
    assertThat(mode(result.file())).isEqualTo("rw-------");
    assertThat(mode(result.file().getParent())).isEqualTo("rwx------");
    MasterKey legacy = result.keyring().legacy().orElseThrow();
    assertThat(legacy.id()).isEqualTo("vault-v1");
    assertThat(legacy.keyCopy()).isEqualTo(HexFormat.of().parseHex(KEY_HEX));
    assertThat(legacy.demo()).isFalse();
    assertThat(legacy.createdAt()).isEqualTo(CLOCK.instant());
    assertThat(KeyringFile.decode(Files.readAllBytes(result.file())).encode()).isEqualTo(result.keyring().encode());
  }

  @Test
  void anUpgradedInstallationWithVaultRowsImportsTheEnvironmentKey() {
    KeyringBootstrap.Result result = open(inputs(KEY_HEX, "vault-v1", 12));

    assertThat(result.created()).isTrue();
    assertThat(result.keyring().legacy().orElseThrow().keyCopy()).isEqualTo(HexFormat.of().parseHex(KEY_HEX));
  }

  @Test
  void laterStartsLoadTheSameKeyringWithTheEnvironmentKeySetOrRemoved() throws IOException {
    KeyringBootstrap.Result first = open(inputs(KEY_HEX, "vault-v1", 0));
    byte[] onDisk = Files.readAllBytes(first.file());

    KeyringBootstrap.Result unchanged = open(inputs(KEY_HEX, "vault-v1", 3));
    KeyringBootstrap.Result removed = open(inputs("", "vault-v1", 3));
    KeyringBootstrap.Result removedWithOtherId = open(inputs(null, "anything", 3));

    for (KeyringBootstrap.Result later : List.of(unchanged, removed, removedWithOtherId)) {
      assertThat(later.created()).isFalse();
      assertThat(later.keyring().encode()).isEqualTo(onDisk);
    }
    assertThat(Files.readAllBytes(first.file())).as("loading never rewrites the file").isEqualTo(onDisk);
  }

  @Test
  void aChangedEnvironmentKeyOrIdRefusesStartup() throws IOException {
    Path file = open(inputs(KEY_HEX, "vault-v1", 0)).file();
    byte[] onDisk = Files.readAllBytes(file);

    assertThatThrownBy(() -> open(inputs(OTHER_KEY_HEX, "vault-v1", 1))).isInstanceOf(IllegalStateException.class)
      .hasMessageContaining("does not match the legacy key in the keyring")
      .satisfies(e -> assertThat(e.getMessage()).doesNotContain(KEY_HEX).doesNotContain(OTHER_KEY_HEX));
    assertThatThrownBy(() -> open(inputs(KEY_HEX, "vault-v2", 1)))
      .hasMessageContaining("does not match the legacy key in the keyring");
    assertThat(Files.readAllBytes(file)).isEqualTo(onDisk);
  }

  @Test
  void aBadChecksumRefusesStartupAndNeverRegenerates() throws IOException {
    Path file = open(inputs(KEY_HEX, "vault-v1", 0)).file();
    byte[] damaged = Files.readAllBytes(file);
    damaged[30] ^= 0x01;
    Files.write(file, damaged);

    for (int attempt = 0; attempt < 2; attempt++)
      assertThatThrownBy(() -> open(inputs(KEY_HEX, "vault-v1", 0))).isInstanceOf(KeyringFileException.class)
        .hasMessage("keyring file refused: the checksum does not match; restore the keyring backup");
    assertThat(Files.readAllBytes(file)).isEqualTo(damaged);
  }

  @Test
  void anEmptyOrForeignFileIsRefusedAndKept() throws IOException {
    Path keyring = directory.subdirectory("keyring");
    Path file = keyring.resolve("keyring.v1");
    directory.writeAtomically(file, new byte[0]);

    assertThatThrownBy(() -> open(inputs(KEY_HEX, "vault-v1", 0))).isInstanceOf(KeyringFileException.class);
    assertThat(Files.size(file)).isZero();
  }

  @Test
  void aKeyringFileWithLoosePermissionsIsRefused() throws IOException {
    Path file = open(inputs(KEY_HEX, "vault-v1", 0)).file();
    Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r--r--"));

    assertThatThrownBy(() -> open(inputs(KEY_HEX, "vault-v1", 0))).hasMessageContaining("group or other permissions");
  }

  @Test
  void vaultRowsWithoutAKeyringOrEnvironmentKeyFailClosed() {
    assertThatThrownBy(() -> open(inputs("", "vault-v1", 1))).isInstanceOf(IllegalStateException.class)
      .hasMessage("keyring refused: vault items exist but there is no keyring file and no KEYNEST_VAULT_KEY_HEX; "
        + "restore the keyring backup");
    assertNoKeyringFile();
  }

  @Test
  void aNewInstallationWithoutTheEnvironmentKeyCreatesAKeyringOfMasterKeysOnly() throws IOException {
    KeyringBootstrap.Result first = open(inputs(null, "vault-v1", 0));

    assertThat(first.created()).isTrue();
    assertThat(first.keyring().legacy()).isEmpty();
    assertThat(first.keyring().active().id()).startsWith("mk:");
    assertThat(first.keyring().pending().id()).startsWith("mk:");
    assertThat(mode(state.resolve("keyring/keyring.v1"))).isEqualTo("rw-------");
    assertThat(open(inputs("", "vault-v1", 0)).created()).isFalse();
  }

  @Test
  void dataKeysWithoutAKeyringFailClosedEvenWithTheEnvironmentKey() {
    String refused = "keyring refused: per-user data keys exist but there is no keyring file; restore the keyring backup";
    // A data key row with no item yet, an item naming a data key, or both: the environment key cannot open either.
    for (var inventory : new VaultEnvelopeInventory[]{new VaultEnvelopeInventory(0, 0, 0, 1),
      new VaultEnvelopeInventory(1, 1, 0, 0), new VaultEnvelopeInventory(5, 2, 3, 2)}) {
      assertThatThrownBy(() -> open(new KeyringBootstrap.Inputs(KEY_HEX, "vault-v1", false, false, inventory)))
        .hasMessage(refused);
      assertThatThrownBy(() -> open(new KeyringBootstrap.Inputs(null, "vault-v1", false, false, inventory)))
        .hasMessage(refused);
    }
    assertNoKeyringFile();
  }

  @Test
  void aLegacyKeyIdThatCollidesWithAKeyringPrefixRefusesTheImport() {
    for (String id : List.of("mk:vault", "dk:" + "0".repeat(32)))
      assertThatThrownBy(() -> open(inputs(KEY_HEX, id, 0)))
        .hasMessage("keyring refused: keynest.vault.key-id must not start with mk: or dk:");
    assertThatThrownBy(() -> open(inputs(KEY_HEX, "x".repeat(256), 0))).hasMessageContaining("1 to 255 UTF-8 bytes");
    assertNoKeyringFile();
  }

  @Test
  void theDemoKeyIsImportedWithItsMarkAndRefusedWhereTheDemoKeyIsForbidden() {
    KeyringBootstrap.Result result = open(
      new KeyringBootstrap.Inputs(VaultKeyProperties.DEMO_KEY_HEX.toUpperCase(), "vault-v1", true, false, 0));
    assertThat(result.keyring().legacy().orElseThrow().demo()).isTrue();

    // With the environment key removed, the keyring's mark still decides.
    assertThatThrownBy(() -> open(new KeyringBootstrap.Inputs("", "vault-v1", true, true, 0)))
      .hasMessage("keyring refused: it contains the documented demo vault key, which this configuration forbids");
    assertThatThrownBy(() -> open(new KeyringBootstrap.Inputs("", "vault-v1", false, false, 0)))
      .hasMessageContaining("documented demo vault key");
    assertThat(open(new KeyringBootstrap.Inputs("", "vault-v1", true, false, 0)).created()).isFalse();
  }

  @Test
  void aForbiddenDemoKeyIsRefusedBeforeAnyKeyringIsWritten() {
    assertThatThrownBy(
      () -> open(new KeyringBootstrap.Inputs(VaultKeyProperties.DEMO_KEY_HEX, "vault-v1", true, true, 0)))
      .hasMessageContaining("documented demo vault key");
    assertThatThrownBy(
      () -> open(new KeyringBootstrap.Inputs(VaultKeyProperties.DEMO_KEY_HEX, "vault-v1", false, false, 0)))
      .hasMessageContaining("documented demo vault key");
    assertNoKeyringFile();
  }

  @Test
  void anEnvironmentKeyNextToAKeyringWithoutALegacyKeyIsRefused() {
    KeyringFile withoutLegacy = KeyringFile.generate(new SecureRandom(), CLOCK.instant(), null);
    directory.writeAtomically(directory.subdirectory("keyring").resolve("keyring.v1"), withoutLegacy.encode());

    assertThatThrownBy(() -> open(inputs(KEY_HEX, "vault-v1", 0)))
      .hasMessageContaining("KEYNEST_VAULT_KEY_HEX is set but the keyring has no legacy key");
    assertThatThrownBy(() -> open(inputs("", "vault-v1", 3)))
      .hasMessageContaining("vault items use the legacy key, and the keyring has none");
    // With no item under the legacy key, a keyring of master keys only is all the vault needs.
    assertThat(open(inputs("", "vault-v1", 0)).keyring().legacy()).isEmpty();
  }

  @Test
  void anInvalidEnvironmentKeyIsRefusedWithoutEchoingIt() {
    assertThatThrownBy(() -> open(inputs("zz".repeat(32), "vault-v1", 0)))
      .hasMessage("keynest.vault.key-hex must be valid hexadecimal");
    assertThatThrownBy(() -> open(inputs("ab".repeat(31), "vault-v1", 0)))
      .hasMessage("keynest.vault.key-hex must decode to 32 bytes");
    assertNoKeyringFile();
  }

  private KeyringBootstrap.Result open(KeyringBootstrap.Inputs inputs) {
    return KeyringBootstrap.open(directory, inputs, new SecureRandom(), CLOCK);
  }

  private static KeyringBootstrap.Inputs inputs(String keyHex, String keyId, long rows) {
    return new KeyringBootstrap.Inputs(keyHex, keyId, false, false, rows);
  }

  private void assertNoKeyringFile() {
    assertThat(Files.exists(state.resolve("keyring/keyring.v1"))).isFalse();
  }

  private static String mode(Path path) throws IOException {
    return PosixFilePermissions.toString(Files.getPosixFilePermissions(path));
  }
}
