package dev.keynest.manager.keyring;

import dev.keynest.manager.ManagerApiApplication;
import dev.keynest.manager.auth.AuthService;
import dev.keynest.manager.auth.UserAccount;
import dev.keynest.manager.testing.TestAccounts;
import dev.keynest.manager.vault.VaultSealMigration;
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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR-0033 §5 (T05): with the keyring on, Manager raises the Seal, item AAD and legacy floors itself once no stored row
 * is below them, records them in the state directory and never lowers them.
 */
@ExtendWith(OutputCaptureExtension.class)
class VaultFloorsIntegrationTest {

  private static final String KEY_HEX = "6d".repeat(32);
  private static final String SECRET = "kE7#gateRaised$9";
  private static final String RAISED = "so Manager raised it and recorded it in vault-floors";

  @TempDir
  Path temp;

  @Test
  void aNewInstallationRaisesItsFloorsAtTheFirstStartAndKeepsThem(CapturedOutput output) throws IOException {
    Path state = ownerOnlyDirectory("state");
    String database = "floors-" + UUID.randomUUID();
    UUID itemId;
    String token;
    try (ConfigurableApplicationContext first = start(database, state)) {
      VaultFloors floors = first.getBean(VaultFloors.class);
      assertThat(floors.sealV2()).isTrue();
      assertThat(floors.aadV2()).isTrue();
      // The legacy floor applies from the next start, which is when the environment key stops being read.
      assertThat(floors.legacyRefused()).isFalse();
      assertThat(first.getBean(KeyringRuntime.class).legacyKey()).isPresent();
      Path record = state.toRealPath().resolve("vault-floors");
      assertThat(Files.readString(record))
        .isEqualTo("keynest-vault-floors 1\nseal-floor=v2\naad-floor=v2\nlegacy-floor=refuse\n");
      assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(record))).isEqualTo("rw-------");
      assertThat(output).contains(RAISED).contains("Seal v1 envelopes are refused")
        .contains("rows below item AAD v2 are refused").contains("the legacy key is refused from the next start");

      token = first.getBean(TestAccounts.class)
        .register("floors-" + UUID.randomUUID() + "@example.invalid", "Synthetic master passphrase!42").token();
      UserAccount owner = first.getBean(AuthService.class).requireUser("Bearer " + token);
      itemId = first.getBean(VaultService.class)
        .create(owner, new VaultService.CreateVaultItemRequest("Floor item", null, null, SECRET, false, null, null, 14))
        .id();
    }

    try (ConfigurableApplicationContext second = start(database, state)) {
      VaultFloors floors = second.getBean(VaultFloors.class);
      assertThat(floors.sealV2()).isTrue();
      assertThat(floors.aadV2()).isTrue();
      assertThat(floors.legacyRefused()).isTrue();
      assertThat(second.getBean(KeyringRuntime.class).legacyKey()).isEmpty();
      UserAccount owner = second.getBean(AuthService.class).requireUser("Bearer " + token);
      assertThat(second.getBean(VaultService.class).reveal(owner, itemId).password()).isEqualTo(SECRET);
      // Nothing new to raise, so nothing new is logged.
      assertThat(output.getOut().split(RAISED, -1)).hasSize(2);
    }
  }

  @Test
  void aRowBelowARecordedFloorStopsTheStartUntilTheOperatorDecides(CapturedOutput output) throws IOException {
    Path state = ownerOnlyDirectory("state");
    String database = "floors-" + UUID.randomUUID();
    try (ConfigurableApplicationContext first = start(database, state)) {
      String token = first.getBean(TestAccounts.class)
        .register("floors-" + UUID.randomUUID() + "@example.invalid", "Synthetic master passphrase!42").token();
      UserAccount owner = first.getBean(AuthService.class).requireUser("Bearer " + token);
      first.getBean(VaultService.class).create(owner,
        new VaultService.CreateVaultItemRequest("Floor item", null, null, SECRET, false, null, null, 14));
      // A database writer, or a restore of an old database, puts back a row below the item AAD floor.
      first.getBean(JdbcTemplate.class).update("UPDATE vault_items SET aad_version = 1");
    }

    assertThatThrownBy(() -> start(database, state)).rootCause()
      .hasMessageContaining("the item AAD floor refused: 1 vault items are still below item AAD v2")
      .hasMessageContaining("recorded in vault-floors in the state directory");
    // The refused start lowered nothing.
    assertThat(Files.readString(state.toRealPath().resolve("vault-floors"))).contains("aad-floor=v2");

    // The deliberate way past it: the operator switches automatic floors off, which ignores the record, with a warning.
    try (ConfigurableApplicationContext rehearsal = start(database, state, "--keynest.vault.automatic-floors=false")) {
      assertThat(output).contains("keynest.vault.automatic-floors=false: the floors Manager raised and recorded in "
        + "vault-floors and vault-metadata-floor are ignored");
      VaultFloors floors = rehearsal.getBean(VaultFloors.class);
      assertThat(floors.sealV2()).isFalse();
      assertThat(floors.aadV2()).isFalse();
      assertThat(floors.legacyRefused()).isFalse();
    }
  }

  @Test
  void anUpgradedInstallationGetsItsFloorsWhenTheMigrationReportsNothingLeft(CapturedOutput output) throws IOException {
    Path state = ownerOnlyDirectory("state");
    String database = "floors-" + UUID.randomUUID();
    String token;
    UUID old;
    // Before the keyring: a Seal v1 item under the environment key.
    try (ConfigurableApplicationContext off = run(database, null, "--keynest.keyring.enabled=false",
      "--keynest.vault.seal-format=v1")) {
      token = off.getBean(TestAccounts.class)
        .register("floors-" + UUID.randomUUID() + "@example.invalid", "Synthetic master passphrase!42").token();
      UserAccount owner = off.getBean(AuthService.class).requireUser("Bearer " + token);
      old = off.getBean(VaultService.class)
        .create(owner, new VaultService.CreateVaultItemRequest("Old item", null, null, SECRET, false, null, null, 14))
        .id();
    }

    // The keyring on, without the migration: rows below every floor, so nothing is raised.
    try (ConfigurableApplicationContext on = start(database, state, "--keynest.vault.seal-format=v2")) {
      assertThat(on.getBean(VaultFloors.class).sealV2()).isFalse();
      assertThat(state.toRealPath().resolve("vault-floors")).doesNotExist();
    }

    try (ConfigurableApplicationContext migrating = start(database, state, "--keynest.vault.seal-format=v2",
      "--keynest.keyring.migration.enabled=true", "--keynest.vault.seal-migration.interval-millis=3600000")) {
      VaultFloors floors = migrating.getBean(VaultFloors.class);
      assertThat(floors.sealV2()).isFalse();
      VaultSealMigration.Batch batch;
      int batches = 0;
      do {
        batch = migrating.getBean(VaultSealMigration.class).runBatch();
        assertThat(++batches).as("a pass must end").isLessThan(100);
      } while (!batch.passComplete());
      assertThat(batch.remaining()).isZero();
      // Raised during the run, with no restart, and recorded.
      assertThat(floors.sealV2()).isTrue();
      assertThat(floors.aadV2()).isTrue();
      assertThat(floors.legacyRefused()).isFalse();
      assertThat(Files.readString(state.toRealPath().resolve("vault-floors")))
        .isEqualTo("keynest-vault-floors 1\nseal-floor=v2\naad-floor=v2\nlegacy-floor=refuse\n");
      UserAccount owner = migrating.getBean(AuthService.class).requireUser("Bearer " + token);
      assertThat(migrating.getBean(VaultService.class).reveal(owner, old).password()).isEqualTo(SECRET);
    }

    // The next start refuses the legacy key and no longer reads the environment key.
    try (ConfigurableApplicationContext next = start(database, state, "--keynest.vault.seal-format=v2")) {
      assertThat(next.getBean(VaultFloors.class).legacyRefused()).isTrue();
      assertThat(next.getBean(KeyringRuntime.class).legacyKey()).isEmpty();
      UserAccount owner = next.getBean(AuthService.class).requireUser("Bearer " + token);
      assertThat(next.getBean(VaultService.class).reveal(owner, old).password()).isEqualTo(SECRET);
    }
  }

  @Test
  void aRecordedFloorRefusesAWriterThatWouldFallBelowIt() throws IOException {
    Path state = ownerOnlyDirectory("state");
    String database = "floors-" + UUID.randomUUID();
    // Before the keyring: a Seal v2 item on item AAD v2, under the environment key.
    try (ConfigurableApplicationContext off = run(database, null, "--keynest.keyring.enabled=false",
      "--keynest.vault.seal-format=v2")) {
      String token = off.getBean(TestAccounts.class)
        .register("floors-" + UUID.randomUUID() + "@example.invalid", "Synthetic master passphrase!42").token();
      UserAccount owner = off.getBean(AuthService.class).requireUser("Bearer " + token);
      off.getBean(VaultService.class).create(owner,
        new VaultService.CreateVaultItemRequest("Old item", null, null, SECRET, false, null, null, 14));
    }
    // The migration on: no row is below the Seal or item AAD floor, so both are raised before anything moves.
    try (ConfigurableApplicationContext migrating = start(database, state, "--keynest.vault.seal-format=v2",
      "--keynest.keyring.migration.enabled=true", "--keynest.vault.seal-migration.interval-millis=3600000")) {
      assertThat(migrating.getBean(VaultFloors.class).sealV2()).isTrue();
    }
    // Back to the legacy key with the v1 writer: new items would be below the recorded floor.
    assertThatThrownBy(() -> start(database, state, "--keynest.vault.seal-format=v1")).rootCause()
      .hasMessageContaining("the Seal floor Manager raised (recorded in vault-floors in the state directory) "
        + "requires keynest.vault.seal-format=v2");
    try (ConfigurableApplicationContext v2 = start(database, state, "--keynest.vault.seal-format=v2")) {
      assertThat(v2.getBean(KeyringRuntime.class).dataKeyWrites()).isFalse();
      assertThat(v2.getBean(VaultFloors.class).sealV2()).isTrue();
    }
  }

  @Test
  void aRecordThatManagerDidNotWriteStopsTheStart() throws IOException {
    Path state = ownerOnlyDirectory("state");
    Path record = state.resolve("vault-floors");
    Files.writeString(record, "keynest-vault-floors 1\nseal-floor=v1\n", StandardCharsets.UTF_8);
    Files.setPosixFilePermissions(record, PosixFilePermissions.fromString("rw-------"));
    assertThatThrownBy(() -> start("floors-" + UUID.randomUUID(), state)).rootCause()
      .hasMessageContaining("vault-floors is not a floor record this Manager wrote");
  }

  @Test
  void withTheKeyringOffOnlyTheSettingsCount() {
    List<String> args = common("floors-" + UUID.randomUUID(), null);
    args.add("--keynest.keyring.enabled=false");
    try (ConfigurableApplicationContext off = new SpringApplicationBuilder(ManagerApiApplication.class)
      .web(WebApplicationType.NONE).run(args.toArray(String[]::new))) {
      VaultFloors floors = off.getBean(VaultFloors.class);
      assertThat(floors.sealV2()).isFalse();
      assertThat(floors.aadV2()).isFalse();
      floors.raiseIfReady();
      assertThat(floors.sealV2()).isFalse();
    }
  }

  private ConfigurableApplicationContext start(String database, Path state, String... extra) {
    List<String> withKeyring = new ArrayList<>(List.of("--keynest.keyring.enabled=true"));
    withKeyring.addAll(List.of(extra));
    return run(database, state, withKeyring.toArray(String[]::new));
  }

  private static ConfigurableApplicationContext run(String database, Path state, String... extra) {
    List<String> args = common(database, state);
    args.addAll(List.of(extra));
    return new SpringApplicationBuilder(ManagerApiApplication.class).web(WebApplicationType.NONE)
      .run(args.toArray(String[]::new));
  }

  private static List<String> common(String database, Path state) {
    List<String> args = new ArrayList<>(
      List.of("--spring.datasource.url=jdbc:h2:mem:" + database + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "--keynest.vault.key-hex=" + KEY_HEX, "--keynest.vault.key-id=vault-floors-test",
        "--keynest.vault.allow-demo-key=false", "--keynest.rate-limit.enabled=false", "--spring.main.banner-mode=off",
        "--keynest.vault.anchor.enabled=false"));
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
