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
import org.springframework.jdbc.core.JdbcTemplate;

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
      LegacyVaultKey key = first.getBean(KeyringRuntime.class).legacyKey().orElseThrow();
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
      assertThat(second.getBean(KeyringRuntime.class).legacyKey().orElseThrow().keyCopy())
        .isEqualTo(HexFormat.of().parseHex(KEY_HEX));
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
      .web(WebApplicationType.NONE).run(off(database, null, KEY_HEX).toArray(String[]::new))) {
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
  void aNewInstallationWithoutTheEnvironmentKeySealsItemsWithDataKeysAndThenNeedsTheKeyring(CapturedOutput output)
    throws IOException {
    Path state = ownerOnlyDirectory("data-keys");
    String database = "keyring-dk-" + UUID.randomUUID();
    String token;
    UUID itemId;
    try (ConfigurableApplicationContext first = start(database, state, "")) {
      KeyringRuntime runtime = first.getBean(KeyringRuntime.class);
      assertThat(runtime.legacyKey()).isEmpty();
      assertThat(runtime.dataKeyWrites()).isTrue();
      assertThat(output).contains("New vault items are sealed with per-user data keys, always as Seal v2.");
      token = first.getBean(TestAccounts.class)
        .register("dk-" + UUID.randomUUID() + "@example.invalid", "Synthetic master passphrase!42").token();
      UserAccount owner = first.getBean(AuthService.class).requireUser("Bearer " + token);
      itemId = first.getBean(VaultService.class).create(owner,
        new VaultService.CreateVaultItemRequest("Data key item", null, null, SECRET, false, null, null, 14)).id();
    }

    try (ConfigurableApplicationContext second = start(database, state, "")) {
      UserAccount owner = second.getBean(AuthService.class).requireUser("Bearer " + token);
      assertThat(second.getBean(VaultService.class).reveal(owner, itemId).password()).isEqualTo(SECRET);
    }

    // ADR-0026 §2: with data keys in use the keyring cannot be switched off.
    assertThatThrownBy(() -> new SpringApplicationBuilder(ManagerApiApplication.class).web(WebApplicationType.NONE)
      .run(off(database, state, KEY_HEX).toArray(String[]::new))).rootCause()
      .hasMessage("keyring refused: per-user data keys are in use, so the keyring cannot be switched off; set "
        + "keynest.keyring.enabled=true");

    // A lost keyring file fails closed even with an environment key set, and no new keyring is written.
    Files.delete(state.toRealPath().resolve("keyring/keyring.v1"));
    assertThatThrownBy(() -> start(database, state, KEY_HEX)).rootCause()
      .hasMessage("keyring refused: per-user data keys exist but there is no keyring file; restore the keyring backup");
    assertThat(state.resolve("keyring/keyring.v1")).doesNotExist();
    assertThat(output).doesNotContain(SECRET);
  }

  @Test
  void legacyRowsThatAppearAfterDataKeysNeverMoveWritesBackToTheLegacyKey(CapturedOutput output) throws IOException {
    Path state = ownerOnlyDirectory("sticky");
    String database = "keyring-sticky-" + UUID.randomUUID();
    try (ConfigurableApplicationContext first = start(database, state, KEY_HEX)) {
      assertThat(first.getBean(KeyringRuntime.class).dataKeyWrites()).isTrue();
      String token = first.getBean(TestAccounts.class)
        .register("sticky-" + UUID.randomUUID() + "@example.invalid", "Synthetic master passphrase!42").token();
      UserAccount owner = first.getBean(AuthService.class).requireUser("Bearer " + token);
      VaultService vault = first.getBean(VaultService.class);
      vault.create(owner, new VaultService.CreateVaultItemRequest("Kept", null, null, SECRET, false, null, null, 14));
      UUID downgraded = vault.create(owner, new VaultService.CreateVaultItemRequest("Downgraded", null, null,
        "dG7#downgradedSecret$9", false, null, null, 14)).id();
      // A database writer, or an older backup, puts a row that looks like a legacy Seal v1 item.
      first.getBean(JdbcTemplate.class).update("UPDATE vault_items SET envelope_bytes = ? WHERE id = ?",
        new byte[]{1, 0, 0, 0}, downgraded);
    }

    try (ConfigurableApplicationContext second = start(database, state, KEY_HEX)) {
      assertThat(second.getBean(KeyringRuntime.class).dataKeyWrites()).isTrue();
      assertThat(output)
        .contains("1 vault items are not under a per-user data key. New items still use per-user " + "data keys.");
      // Another user, so the duplicate check never opens the damaged row.
      String other = second.getBean(TestAccounts.class)
        .register("sticky-other-" + UUID.randomUUID() + "@example.invalid", "Synthetic master passphrase!42").token();
      UserAccount owner = second.getBean(AuthService.class).requireUser("Bearer " + other);
      UUID after = second.getBean(VaultService.class)
        .create(owner,
          new VaultService.CreateVaultItemRequest("After", null, null, "sT7#afterSecret$9", false, null, null, 14))
        .id();
      byte[] envelope = second.getBean(JdbcTemplate.class)
        .queryForObject("SELECT envelope_bytes FROM vault_items WHERE id = ?", byte[].class, after);
      assertThat(VaultEnvelopeInventory.refersToDataKey(envelope)).isTrue();
    }
  }

  @Test
  void aKeyringThatDoesNotWrapTheStoredDataKeysRefusesStartup() throws IOException {
    Path state = ownerOnlyDirectory("mine");
    Path elsewhere = ownerOnlyDirectory("elsewhere");
    String database = "keyring-mismatch-" + UUID.randomUUID();
    try (ConfigurableApplicationContext first = start(database, state, "")) {
      String token = first.getBean(TestAccounts.class)
        .register("mismatch-" + UUID.randomUUID() + "@example.invalid", "Synthetic master passphrase!42").token();
      UserAccount owner = first.getBean(AuthService.class).requireUser("Bearer " + token);
      first.getBean(VaultService.class).create(owner,
        new VaultService.CreateVaultItemRequest("Mine", null, null, SECRET, false, null, null, 14));
    }
    // Another installation's keyring, restored over this one's by mistake.
    try (ConfigurableApplicationContext other = start("keyring-other-" + UUID.randomUUID(), elsewhere, "")) {
      assertThat(other.getBean(KeyringRuntime.class).keyring()).isPresent();
    }
    Path mine = state.toRealPath().resolve("keyring/keyring.v1");
    Files.write(mine, Files.readAllBytes(elsewhere.toRealPath().resolve("keyring/keyring.v1")));

    assertThatThrownBy(() -> start(database, state, "")).rootCause()
      .hasMessage("keyring refused: stored data keys are wrapped with a master key this keyring does not have; "
        + "restore the keyring backup that belongs to this database");
  }

  @Test
  void anUpgradedInstallationKeepsWritingWithTheLegacyKey(CapturedOutput output) {
    String database = "keyring-upgrade-" + UUID.randomUUID();
    String token;
    try (ConfigurableApplicationContext off = new SpringApplicationBuilder(ManagerApiApplication.class)
      .web(WebApplicationType.NONE).run(off(database, null, KEY_HEX).toArray(String[]::new))) {
      token = off.getBean(TestAccounts.class)
        .register("upgrade-" + UUID.randomUUID() + "@example.invalid", "Synthetic master passphrase!42").token();
      UserAccount owner = off.getBean(AuthService.class).requireUser("Bearer " + token);
      off.getBean(VaultService.class).create(owner,
        new VaultService.CreateVaultItemRequest("Before", null, null, SECRET, false, null, null, 14));
    }

    try (ConfigurableApplicationContext on = start(database, null, KEY_HEX)) {
      assertThat(on.getBean(KeyringRuntime.class).dataKeyWrites()).isFalse();
      assertThat(output)
        .contains("Stored vault items use the legacy key, so new items keep using it until they are " + "migrated.");
      UserAccount owner = on.getBean(AuthService.class).requireUser("Bearer " + token);
      UUID after = on.getBean(VaultService.class)
        .create(owner,
          new VaultService.CreateVaultItemRequest("After", null, null, "uP7#afterSecret$9", false, null, null, 14))
        .id();
      JdbcTemplate jdbc = on.getBean(JdbcTemplate.class);
      byte[] envelope = jdbc.queryForObject("SELECT envelope_bytes FROM vault_items WHERE id = ?", byte[].class, after);
      // The installation's configured Seal v1 writer and its legacy key, exactly as before the keyring.
      assertThat(envelope[0]).isEqualTo((byte) 1);
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM user_data_keys", Long.class)).isZero();
      assertThat(on.getBean(VaultService.class).reveal(owner, after).password()).isEqualTo("uP7#afterSecret$9");
    }
  }

  @Test
  void theKeyringIsOnByDefault() throws IOException {
    Path state = ownerOnlyDirectory("default");
    try (ConfigurableApplicationContext context = new SpringApplicationBuilder(ManagerApiApplication.class)
      .web(WebApplicationType.NONE)
      .run(common("keyring-default-" + UUID.randomUUID(), state, KEY_HEX).toArray(String[]::new))) {
      assertThat(context.getBean(KeyringRuntime.class).enabled()).isTrue();
    }
    assertThat(state.resolve("keyring/keyring.v1")).exists();
  }

  @Test
  void switchedOffTheKeyringTouchesNoStateDirectory(CapturedOutput output) throws IOException {
    Path state = temp.resolve("never-created");
    try (ConfigurableApplicationContext context = new SpringApplicationBuilder(ManagerApiApplication.class)
      .web(WebApplicationType.NONE)
      .run(off("keyring-off-" + UUID.randomUUID(), state, KEY_HEX).toArray(String[]::new))) {
      assertThat(context.getBean(KeyringRuntime.class).enabled()).isFalse();
      assertThat(context.getBean(KeyringRuntime.class).legacyKey().orElseThrow().keyCopy())
        .isEqualTo(HexFormat.of().parseHex(KEY_HEX));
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

  /** The keyring switched off, as on a host without a persistent disk. */
  private static List<String> off(String database, Path state, String keyHex) {
    List<String> args = common(database, state, keyHex);
    args.add("--keynest.keyring.enabled=false");
    return args;
  }

  private static List<String> common(String database, Path state, String keyHex) {
    List<String> args = new ArrayList<>(
      List.of("--spring.datasource.url=jdbc:h2:mem:" + database + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "--keynest.vault.key-hex=" + keyHex, "--keynest.vault.key-id=vault-keyring-test",
        "--keynest.vault.allow-demo-key=false", "--keynest.rate-limit.enabled=false", "--spring.main.banner-mode=off",
        // The keyring's own startup; the rollback anchor's is covered by VaultAnchorStartupIntegrationTest.
        "--keynest.vault.anchor.enabled=false",
        // The keyring's own startup with the legacy key kept; Manager's automatic floors (ADR-0033 T05), which refuse
        // it from the second start of a new installation, are covered by VaultFloorsIntegrationTest.
        "--keynest.vault.automatic-floors=false"));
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
