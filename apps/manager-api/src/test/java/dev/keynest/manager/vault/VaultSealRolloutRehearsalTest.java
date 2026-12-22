package dev.keynest.manager.vault;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.keynest.manager.ManagerApiApplication;
import dev.keynest.manager.auth.AuthService;
import dev.keynest.manager.auth.UserAccount;
import dev.keynest.manager.config.VaultKeyProperties;
import dev.keynest.manager.testing.TestAccounts;
import dev.keynest.seal.KeynestSeal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * ADR-0024 required evidence §4, rehearsed end to end with real API starts against one database:
 *
 * <ol>
 * <li>v1 era: items are written as v1, and a database backup is taken;</li>
 * <li>rollout: v2 writer plus migration, then the Seal floor and the item AAD floor are raised (ADR-0025 §1);</li>
 * <li>database-backup restore with raised floors: startup refuses, so the operator lowers the floors, restores, runs
 * the migration again and raises the floors; every item still reveals;</li>
 * <li>an installation that finished the migration with an earlier release (rows on Seal v2 with item AAD v1) still
 * starts with the Seal floor, the item AAD floor refuses to start until the migration has run again, and every item
 * still reveals.</li>
 * </ol>
 */
class VaultSealRolloutRehearsalTest {
  private static final String DATABASE = "jdbc:h2:mem:seal-rehearsal-" + UUID.randomUUID()
    + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1";
  private static final String ACCOUNT = "Synthetic master passphrase!42";

  private static ConfigurableApplicationContext start(String... properties) {
    List<String> all = new ArrayList<>(
      List.of("spring.datasource.url=" + DATABASE, "server.port=0", "keynest.rate-limit.enabled=false",
        // The ADR-0024 rollout is about the environment key: the keyring stays off (ADR-0026 keyring-off mode).
        "keynest.keyring.enabled=false"));
    all.addAll(List.of(properties));
    // Command-line arguments outrank application.properties (builder default properties would not).
    return new SpringApplicationBuilder(ManagerApiApplication.class)
      .run(all.stream().map(property -> "--" + property).toArray(String[]::new));
  }

  private static UserAccount owner(ConfigurableApplicationContext context, String email) {
    return context.getBean(AuthService.class)
      .requireUser("Bearer " + context.getBean(AuthService.class).login(email, ACCOUNT).token());
  }

  private static void migrateAll(ConfigurableApplicationContext context) {
    var migration = context.getBean(VaultSealMigration.class);
    VaultSealMigration.Batch batch;
    do {
      batch = migration.runBatch();
    } while (!batch.passComplete());
    assertThat(batch.remaining()).isZero();
  }

  private static void assertRevealsAsV2(ConfigurableApplicationContext context, String email, List<UUID> ids) {
    UserAccount owner = owner(context, email);
    var vault = context.getBean(VaultService.class);
    var items = context.getBean(VaultItemRepository.class);
    for (int i = 0; i < ids.size(); i++) {
      assertThat(vault.reveal(owner, ids.get(i)).password()).isEqualTo("aB2#mango" + "rst".charAt(i) + "C3$deF4%");
      assertThat(items.findById(ids.get(i)).orElseThrow().getEnvelopeBytes()[0]).isEqualTo((byte) 2);
      assertThat(items.findById(ids.get(i)).orElseThrow().getAadVersion()).isEqualTo(VaultItemAad.VERSION_ITEM_V3);
    }
  }

  /** What an earlier release's migration left: each row on Seal v2 with item AAD v1, at its current generation. */
  private static void rewriteAsEarlierRelease(ConfigurableApplicationContext context, List<UUID> ids) {
    var keys = context.getBean(VaultKeyProperties.class);
    var items = context.getBean(VaultItemRepository.class);
    var jdbc = new JdbcTemplate(context.getBean(DataSource.class));
    byte[] key = HexFormat.of().parseHex(keys.getKeyHex());
    for (int i = 0; i < ids.size(); i++) {
      VaultItem row = items.findById(ids.get(i)).orElseThrow();
      byte[] envelope = new KeynestSeal()
        .sealV2(("aB2#mango" + "rst".charAt(i) + "C3$deF4%").getBytes(StandardCharsets.UTF_8), key, keys.getKeyId(),
          VaultItemAad.itemV1(row.getUserId(), row.getId(), row.getPolicyId()))
        .toBytes();
      // An earlier release kept the details plain (ADR-0035 §6).
      jdbc.update(
        "update vault_items set envelope_bytes = ?, seal_version = 2, aad_version = 1, label = ?, url = ?, "
          + "username = ?, item_rules = ?, policy_id = ?, metadata_envelope = NULL where id = ?",
        envelope, row.getLabel(), row.getUrl(), row.getUsername(), row.getItemRules(), row.getPolicyId(), row.getId());
    }
  }

  @Test
  void rolloutAndDatabaseBackupRestoreWithARaisedFloor(@TempDir Path dir) throws Exception {
    Path backup = dir.resolve("pre-floor.sql");
    String email = "rehearsal-" + UUID.randomUUID() + "@example.invalid";
    List<UUID> ids = new ArrayList<>();

    // 1. v1 era: write v1 items, then take a database backup.
    try (var v1Era = start()) {
      v1Era.getBean(TestAccounts.class).register(email, ACCOUNT);
      UserAccount owner = owner(v1Era, email);
      for (int i = 0; i < 3; i++)
        ids
          .add(v1Era.getBean(VaultService.class).create(owner, new VaultService.CreateVaultItemRequest("Rehearsal " + i,
            null, null, "aB2#mango" + "rst".charAt(i) + "C3$deF4%", false, null, null, 14)).id());
      new JdbcTemplate(v1Era.getBean(DataSource.class)).execute("SCRIPT TO '" + backup + "'");
    }
    assertThat(Files.size(backup)).isPositive();

    // 2. Rollout: v2 writer plus migration, then raise the Seal floor and the item AAD floor.
    try (var rollout = start("keynest.vault.seal-format=v2")) {
      migrateAll(rollout);
    }
    try (
      var raised = start("keynest.vault.seal-format=v2", "keynest.vault.seal-floor=v2", "keynest.vault.aad-floor=v2")) {
      assertRevealsAsV2(raised, email, ids);
      // Restore the pre-floor database backup while this instance is still up, then stop it.
      dev.keynest.manager.testing.RestoreWhileRunning.restore(new JdbcTemplate(raised.getBean(DataSource.class)),
        backup);
    }

    // 3. The restored database holds v1 rows: the raised floors refuse to start.
    assertThatThrownBy(
      () -> start("keynest.vault.seal-format=v2", "keynest.vault.seal-floor=v2", "keynest.vault.aad-floor=v2").close())
      .hasStackTraceContaining("3 vault items still need the Seal v2 migration");

    // Lower the floors, run the migration again, raise the floors.
    try (var lowered = start("keynest.vault.seal-format=v2")) {
      migrateAll(lowered);
    }
    try (var raisedAgain = start("keynest.vault.seal-format=v2", "keynest.vault.seal-floor=v2",
      "keynest.vault.aad-floor=v2")) {
      assertRevealsAsV2(raisedAgain, email, ids);
    }

    // 4. Rows as an earlier release's migration left them: the Seal floor still starts and every item reveals, the
    // item AAD floor refuses until the migration has moved them to item AAD v2.
    try (var lowered = start("keynest.vault.seal-format=v2")) {
      rewriteAsEarlierRelease(lowered, ids);
    }
    try (var sealFloorOnly = start("keynest.vault.seal-format=v2", "keynest.vault.seal-floor=v2")) {
      UserAccount owner = owner(sealFloorOnly, email);
      for (int i = 0; i < ids.size(); i++)
        assertThat(sealFloorOnly.getBean(VaultService.class).reveal(owner, ids.get(i)).password())
          .isEqualTo("aB2#mango" + "rst".charAt(i) + "C3$deF4%");
    }
    assertThatThrownBy(
      () -> start("keynest.vault.seal-format=v2", "keynest.vault.seal-floor=v2", "keynest.vault.aad-floor=v2").close())
      .hasStackTraceContaining("keynest.vault.aad-floor=v2 refused: 3 vault items are still below item AAD v2");
    try (var migrating = start("keynest.vault.seal-format=v2", "keynest.vault.seal-floor=v2")) {
      migrateAll(migrating);
    }
    try (var floored = start("keynest.vault.seal-format=v2", "keynest.vault.seal-floor=v2",
      "keynest.vault.aad-floor=v2")) {
      assertRevealsAsV2(floored, email, ids);
    }
  }
}
