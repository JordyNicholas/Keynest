package dev.keynest.manager.keyring;

import dev.keynest.manager.ManagerApiApplication;
import dev.keynest.manager.auth.AuthService;
import dev.keynest.manager.auth.UserAccount;
import dev.keynest.manager.state.StateDirectoryException;
import dev.keynest.manager.testing.TestAccounts;
import dev.keynest.manager.vault.VaultService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ConfigurableApplicationContext;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Starts the Manager against a real state directory (ADR-0026 §2, ADR-0025 §2): the keyring is created on the first
 * start, reused on later ones with the environment key kept or removed, and refused when that key changes or another
 * instance holds the directory.
 */
@ExtendWith(OutputCaptureExtension.class)
class KeyringStartupIntegrationTest {

  private static final String KEY_HEX = "5e".repeat(32);
  private static final String SECRET = "kE7#keyringRestart$9";

  @TempDir
  Path temp;

  @Test
  void theKeyringSurvivesRestartsAndItemsStayReadableWithTheEnvironmentKeyRemoved(CapturedOutput output)
    throws IOException {
    Path state = ownerOnlyDirectory("state");
    String database = "keyring-" + UUID.randomUUID();
    UUID itemId;
    String token;
    try (ConfigurableApplicationContext first = start(database, state, KEY_HEX)) {
      Path file = state.toRealPath().resolve("keyring/keyring.v1");
      assertThat(file).exists();
      assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(file))).isEqualTo("rw-------");
      LegacyVaultKey key = first.getBean(LegacyVaultKey.class);
      assertThat(key.keyId()).isEqualTo("vault-keyring-test");
      assertThat(key.keyCopy()).isEqualTo(HexFormat.of().parseHex(KEY_HEX));
      assertThat(output).contains("Keyring created at " + file)
        .contains("Keep the Keynest state directory on a persistent volume and back it up");

      token = first.getBean(TestAccounts.class)
        .register("keyring-" + UUID.randomUUID() + "@example.invalid", "Synthetic master passphrase!42").token();
      UserAccount owner = first.getBean(AuthService.class).requireUser("Bearer " + token);
      itemId = first.getBean(VaultService.class).create(owner,
        new VaultService.CreateVaultItemRequest("Keyring item", null, null, SECRET, false, null, null, 14)).id();
    }

    try (ConfigurableApplicationContext second = start(database, state, "")) {
      assertThat(second.getBean(LegacyVaultKey.class).keyCopy()).isEqualTo(HexFormat.of().parseHex(KEY_HEX));
      UserAccount owner = second.getBean(AuthService.class).requireUser("Bearer " + token);
      assertThat(second.getBean(VaultService.class).reveal(owner, itemId).password()).isEqualTo(SECRET);
      assertThat(output).contains("Keyring loaded from")
        .contains("KEYNEST_VAULT_KEY_HEX is not set; the legacy vault key comes from the keyring.");

      assertThatThrownBy(() -> start(database, state, KEY_HEX)).hasRootCauseInstanceOf(StateDirectoryException.class)
        .rootCause().hasMessageContaining("another Keynest instance holds its lock");
    }

    assertThatThrownBy(() -> start(database, state, "cd".repeat(32))).rootCause()
      .hasMessageContaining("does not match the legacy key in the keyring");
    assertThat(output).doesNotContain(KEY_HEX).doesNotContain(KEY_HEX.toUpperCase()).doesNotContain("cd".repeat(32))
      .doesNotContain(SECRET);
  }

  @Test
  void vaultRowsWithoutKeyringOrEnvironmentKeyRefuseStartup() throws IOException {
    String database = "keyring-off-" + UUID.randomUUID();
    String token;
    try (ConfigurableApplicationContext off = new SpringApplicationBuilder(ManagerApiApplication.class)
      .web(WebApplicationType.NONE).run(common(database, null, KEY_HEX).toArray(String[]::new))) {
      token = off.getBean(TestAccounts.class)
        .register("rows-" + UUID.randomUUID() + "@example.invalid", "Synthetic master passphrase!42").token();
      UserAccount owner = off.getBean(AuthService.class).requireUser("Bearer " + token);
      off.getBean(VaultService.class).create(owner,
        new VaultService.CreateVaultItemRequest("Existing", null, null, SECRET, false, null, null, 14));
    }
    Path state = ownerOnlyDirectory("upgrade");

    assertThatThrownBy(() -> start(database, state, "")).rootCause()
      .hasMessageContaining("vault items exist but there is no keyring file and no KEYNEST_VAULT_KEY_HEX");
    assertThat(state.resolve("keyring/keyring.v1")).doesNotExist();
  }

  @Test
  void theKeyringIsOffByDefaultAndTouchesNoStateDirectory(CapturedOutput output) throws IOException {
    Path state = temp.resolve("never-created");
    try (ConfigurableApplicationContext context = new SpringApplicationBuilder(ManagerApiApplication.class)
      .web(WebApplicationType.NONE)
      .run(common("keyring-default-" + UUID.randomUUID(), state, KEY_HEX).toArray(String[]::new))) {
      assertThat(context.getBean(KeyringRuntime.class).enabled()).isFalse();
      assertThat(context.getBean(LegacyVaultKey.class).keyCopy()).isEqualTo(HexFormat.of().parseHex(KEY_HEX));
    }
    assertThat(state).doesNotExist();
    assertThat(output).contains("Keyring is off (keynest.keyring.enabled=false)");
  }

  @Test
  void anInMemoryDatabaseGetsATemporaryStateDirectoryThatIsRemovedAtShutdown(CapturedOutput output) {
    Path keyringFile;
    try (ConfigurableApplicationContext context = start("keyring-temp-" + UUID.randomUUID(), null, KEY_HEX)) {
      KeyringRuntime runtime = context.getBean(KeyringRuntime.class);
      assertThat(runtime.enabled()).isTrue();
      keyringFile = runtime.keyringFile().orElseThrow();
      assertThat(keyringFile).exists();
      assertThat(output).contains("Keyring created in a temporary state directory for the in-memory database");
    }
    assertThat(keyringFile.getParent().getParent()).doesNotExist();
  }

  @Test
  void aStateDirectoryWithGroupPermissionsRefusesStartup() throws IOException {
    Path state = ownerOnlyDirectory("loose");
    Files.setPosixFilePermissions(state, PosixFilePermissions.fromString("rwxr-x---"));

    assertThatThrownBy(() -> start("keyring-loose-" + UUID.randomUUID(), state, KEY_HEX)).rootCause()
      .isInstanceOf(StateDirectoryException.class).hasMessageContaining("group or other permissions");
  }

  private ConfigurableApplicationContext start(String database, Path state, String keyHex) {
    List<String> args = common(database, state, keyHex);
    args.add("--keynest.keyring.enabled=true");
    return new SpringApplicationBuilder(ManagerApiApplication.class).web(WebApplicationType.NONE)
      .run(args.toArray(String[]::new));
  }

  private static List<String> common(String database, Path state, String keyHex) {
    List<String> args = new ArrayList<>(
      List.of("--spring.datasource.url=jdbc:h2:mem:" + database + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "--keynest.vault.key-hex=" + keyHex, "--keynest.vault.key-id=vault-keyring-test",
        "--keynest.vault.allow-demo-key=false", "--keynest.rate-limit.enabled=false", "--spring.main.banner-mode=off"));
    if (state != null)
      args.add("--keynest.state-dir=" + state);
    return args;
  }

  private Path ownerOnlyDirectory(String name) throws IOException {
    Path path = Files.createDirectory(temp.resolve(name));
    Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwx------"));
    return path;
  }
}
