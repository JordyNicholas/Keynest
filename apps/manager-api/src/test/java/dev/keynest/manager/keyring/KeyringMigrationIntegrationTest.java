package dev.keynest.manager.keyring;

import dev.keynest.manager.ManagerApiApplication;
import dev.keynest.manager.auth.AuthService;
import dev.keynest.manager.auth.UserAccount;
import dev.keynest.manager.testing.TestAccounts;
import dev.keynest.manager.vault.VaultItem;
import dev.keynest.manager.vault.VaultItemRepository;
import dev.keynest.manager.vault.VaultSealMigration;
import dev.keynest.manager.vault.VaultService;
import dev.keynest.seal.KeynestSeal;
import dev.keynest.seal.SealV2Envelope;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ConfigurableApplicationContext;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR-0026 §4 on a real state directory: an upgraded installation moves its stored items from the legacy key to
 * per-user data keys with {@code keynest.keyring.migration.enabled=true}, one target per row (Seal v2, item AAD v2,
 * data key), across restarts and concurrent edits; then the Seal floor and the legacy floor are raised in order, after
 * which the legacy key is neither loaded nor read from the environment, and a row under the legacy key refuses startup.
 */
@ExtendWith(OutputCaptureExtension.class)
class KeyringMigrationIntegrationTest {

  private static final String KEY_HEX = "6a".repeat(32);
  private static final String OTHER_KEY_HEX = "cd".repeat(32);
  private static final String KEY_ID = "vault-keyring-migration";
  private static final String ACCOUNT = "Synthetic master passphrase!42";

  @TempDir
  Path temp;

  @Test
  void anUpgradedInstallationMovesToDataKeysAndThenRaisesBothFloors(CapturedOutput output) throws Exception {
    Path state = ownerOnlyDirectory("state");
    String database = "keyring-migration-" + UUID.randomUUID();
    Map<UUID, String> secrets = new LinkedHashMap<>();
    byte[] legacySecond;
    byte[] legacySecondMetadata;
    long legacySecondGeneration;
    byte[] migratedFirst;
    String firstToken;
    String secondToken;

    // Before the keyring: one item as Seal v1, then two as Seal v2, all under the environment key.
    try (ConfigurableApplicationContext off = run(database, null, KEY_HEX, "--keynest.keyring.enabled=false",
      "--keynest.vault.seal-format=v1")) {
      firstToken = register(off, "first");
      secrets.put(create(off, firstToken, "Old format", "mG4#migrateFirst$7"), "mG4#migrateFirst$7");
    }
    try (ConfigurableApplicationContext off = run(database, null, KEY_HEX, "--keynest.keyring.enabled=false",
      "--keynest.vault.seal-format=v2")) {
      secondToken = register(off, "second");
      secrets.put(create(off, secondToken, "Second user", "pQ8#secondUser$5"), "pQ8#secondUser$5");
      secrets.put(create(off, secondToken, "Third entry", "wX6#thirdEntry$3"), "wX6#thirdEntry$3");
    }

    // The migration and the legacy floor are refused without what they need.
    assertThatThrownBy(() -> run(database, state, KEY_HEX, "--keynest.keyring.enabled=true",
      "--keynest.keyring.migration.enabled=true", "--keynest.vault.seal-format=v1")).rootCause()
      .hasMessage("keynest.keyring.migration.enabled requires keynest.vault.seal-format=v2");
    assertThatThrownBy(() -> run(database, state, KEY_HEX, "--keynest.keyring.enabled=false",
      "--keynest.vault.seal-format=v2", "--keynest.keyring.migration.enabled=true")).rootCause()
      .hasMessage("keynest.keyring.migration.enabled requires keynest.keyring.enabled=true");
    assertThatThrownBy(() -> run(database, state, KEY_HEX, "--keynest.keyring.enabled=true",
      "--keynest.vault.seal-format=v2", "--keynest.keyring.legacy-floor=refuse")).rootCause().hasMessage(
        "keynest.keyring.legacy-floor=refuse requires keynest.vault.seal-floor=v2; raise the Seal floor first");

    // The keyring on, without the migration: an upgraded installation keeps writing with the legacy key.
    try (ConfigurableApplicationContext on = run(database, state, KEY_HEX, "--keynest.keyring.enabled=true",
      "--keynest.vault.seal-format=v2")) {
      assertThat(on.getBean(KeyringRuntime.class).dataKeyWrites()).isFalse();
      // Kept to put the row back under the legacy key later, like a restore of an older dump would.
      VaultItem second = on.getBean(VaultItemRepository.class).findById(List.copyOf(secrets.keySet()).get(1))
        .orElseThrow();
      legacySecond = second.getEnvelopeBytes().clone();
      // Item AAD v3 binds the envelope to its generation, and the sealed metadata beside it (ADR-0025 §1, ADR-0035), so
      // a restore puts back all three.
      assertThat(second.getAadVersion()).isEqualTo(3);
      legacySecondMetadata = jdbcBytes(on, second.getId());
      legacySecondGeneration = second.getGeneration();
    }

    try (ConfigurableApplicationContext migrating = migrating(database, state)) {
      assertThat(migrating.getBean(KeyringRuntime.class).dataKeyWrites()).isTrue();
      assertThat(output).contains("Keyring migration is on: new vault items are sealed with per-user data keys, and "
        + "the Seal migration moves 3 stored items to them in batches.");
      VaultItemRepository items = migrating.getBean(VaultItemRepository.class);
      assertThat(items.countDataKeyMigrationPending()).isEqualTo(3);

      // New writes use data keys at once.
      UUID fresh = create(migrating, firstToken, "During migration", "nV5#duringMove$8");
      secrets.put(fresh, "nV5#duringMove$8");
      assertThat(dataKeyId(items.findById(fresh).orElseThrow())).startsWith("dk:");

      // A first batch, then a "restart": a fresh runner continues from the rows themselves.
      VaultSealMigration.Batch first = migrating.getBean(VaultSealMigration.class).runBatch();
      assertThat(first.migrated()).isEqualTo(2);
      assertThat(first.passComplete()).isFalse();
    }

    try (ConfigurableApplicationContext migrating = migrating(database, state)) {
      VaultItemRepository items = migrating.getBean(VaultItemRepository.class);
      assertThat(items.countDataKeyMigrationPending()).isEqualTo(1);
      List<VaultSealMigration.Batch> pass = runPass(migrating.getBean(VaultSealMigration.class));
      assertThat(pass.stream().mapToInt(VaultSealMigration.Batch::migrated).sum()).isEqualTo(1);
      assertThat(pass.getLast().remaining()).isZero();
      assertThat(output).contains("Keyring migration complete").contains(
        "raise keynest.vault.seal-floor=v2, then keynest.vault.aad-floor=v2, then keynest.keyring.legacy-floor=refuse");

      // One target per row: Seal v2, item AAD v3 with the metadata sealed (ADR-0035), the owner's data key; every item
      // still reveals.
      for (VaultItem row : items.findAll()) {
        assertThat(row.getEnvelopeBytes()[0]).isEqualTo((byte) 2);
        assertThat(row.getSealVersion()).isEqualTo((short) 2);
        assertThat(row.getAadVersion()).isEqualTo(3);
        assertThat(row.getDataKeySealed()).isTrue();
        assertThat(dataKeyId(row)).startsWith("dk:");
      }
      assertRevealsAll(migrating, secrets, firstToken, secondToken);
      migratedFirst = items.findById(secrets.keySet().iterator().next()).orElseThrow().getEnvelopeBytes().clone();

      // Idempotent: a second pass touches nothing.
      List<VaultSealMigration.Batch> again = runPass(migrating.getBean(VaultSealMigration.class));
      assertThat(again.stream().mapToInt(VaultSealMigration.Batch::visited).sum()).isZero();
    }

    // Both floors raised, in order, with a different environment key that must not even be read.
    try (ConfigurableApplicationContext floored = floored(database, state, OTHER_KEY_HEX)) {
      assertThat(floored.getBean(KeyringRuntime.class).legacyKey()).isEmpty();
      assertThat(output).contains("The legacy floor is raised: items under the legacy key are refused, and "
        + "KEYNEST_VAULT_KEY_HEX is not read.");
      assertRevealsAll(floored, secrets, firstToken, secondToken);

      // Reads refuse the legacy key with their own reason, even for an envelope that would open with it.
      UserAccount owner = floored.getBean(AuthService.class).requireUser("Bearer " + firstToken);
      assertThatThrownBy(() -> floored.getBean(VaultKeys.class).forRead(owner.getId(), legacyEnvelope()))
        .isInstanceOfSatisfying(DataKeyWrapFailure.class,
          failure -> assertThat(failure.reason()).isEqualTo(DataKeyWrapFailure.Reason.LEGACY_FLOOR))
        .hasMessage("vault key refused: the legacy key is below keynest.keyring.legacy-floor");
    }
    // Without any environment key, too.
    try (ConfigurableApplicationContext floored = floored(database, state, "")) {
      assertRevealsAll(floored, secrets, firstToken, secondToken);
    }

    // Rows put back under the legacy key but still recorded as on a data key (a database writer, a mixed restore): one
    // that opens with the legacy key, and one that does not open at all. Startup under the floor refuses both.
    List<UUID> ids = List.copyOf(secrets.keySet());
    setEnvelope(database, ids.get(1), legacySecond);
    setMetadata(database, ids.get(1), legacySecondMetadata);
    setGeneration(database, ids.get(1), legacySecondGeneration);
    setEnvelope(database, ids.get(0), legacyEnvelope());
    assertThatThrownBy(() -> floored(database, state, OTHER_KEY_HEX)).rootCause()
      .hasMessage("keynest.keyring.legacy-floor=refuse refused: 2 vault items or second-factor secrets "
        + "still use the legacy key; finish the migration with keynest.keyring.migration.enabled=true first");

    // Migrating again puts them back into the pending set; the row that opens moves, the other is counted and stays.
    try (ConfigurableApplicationContext migrating = migrating(database, state)) {
      assertThat(output)
        .contains("2 vault items were recorded as on a data key but use the legacy key; the migration moves them.");
      List<VaultSealMigration.Batch> pass = runPass(migrating.getBean(VaultSealMigration.class));
      assertThat(pass.stream().mapToInt(VaultSealMigration.Batch::migrated).sum()).isEqualTo(1);
      assertThat(pass.stream().mapToInt(VaultSealMigration.Batch::failed).sum()).isEqualTo(1);
      assertThat(pass.getLast().remaining()).isEqualTo(1);
      assertThat(output)
        .contains("Keyring migration pass: 1 rows migrated, 1 rows could not be migrated, 1 rows " + "pending.");
      VaultItem moved = migrating.getBean(VaultItemRepository.class).findById(ids.get(1)).orElseThrow();
      assertThat(dataKeyId(moved)).startsWith("dk:");
    }
    assertThatThrownBy(() -> floored(database, state, OTHER_KEY_HEX)).rootCause()
      .hasMessage("keynest.keyring.legacy-floor=refuse refused: 1 vault items or second-factor secrets "
        + "still use the legacy key; finish the migration with keynest.keyring.migration.enabled=true first");

    // With the broken row restored from its data key backup, the floor is accepted again.
    setEnvelope(database, ids.get(0), migratedFirst);
    try (ConfigurableApplicationContext floored = floored(database, state, OTHER_KEY_HEX)) {
      assertRevealsAll(floored, secrets, firstToken, secondToken);
    }

    // Lowered in reverse: the legacy floor back to allow loads the legacy key from the keyring again.
    try (ConfigurableApplicationContext lowered = run(database, state, "", "--keynest.keyring.enabled=true",
      "--keynest.vault.seal-format=v2", "--keynest.vault.seal-floor=v2", "--keynest.keyring.legacy-floor=allow")) {
      assertThat(lowered.getBean(KeyringRuntime.class).legacyKey()).isPresent();
      assertThat(lowered.getBean(KeyringRuntime.class).dataKeyWrites()).isTrue();
      assertRevealsAll(lowered, secrets, firstToken, secondToken);
    }

    assertThat(output).doesNotContain(KEY_HEX).doesNotContain(OTHER_KEY_HEX);
    for (String secret : secrets.values())
      assertThat(output).doesNotContain(secret);
  }

  @Test
  void aConcurrentEditHoldingTheOwnerLockIsNeverOverwrittenByTheMigration() throws Exception {
    Path state = ownerOnlyDirectory("concurrent");
    String database = "keyring-migration-edit-" + UUID.randomUUID();
    String token;
    UUID id;
    try (ConfigurableApplicationContext off = run(database, null, KEY_HEX, "--keynest.keyring.enabled=false",
      "--keynest.vault.seal-format=v2")) {
      token = register(off, "edit");
      id = create(off, token, "Edited", "kT3#beforeEdit$6");
    }
    try (ConfigurableApplicationContext migrating = migrating(database, state)) {
      UserAccount owner = migrating.getBean(AuthService.class).requireUser("Bearer " + token);
      VaultService vault = migrating.getBean(VaultService.class);
      var transactions = migrating.getBean(org.springframework.transaction.support.TransactionTemplate.class);
      var users = migrating.getBean(dev.keynest.manager.auth.UserAccountRepository.class);
      var locked = new CountDownLatch(1);
      var editor = Executors.newSingleThreadExecutor();
      try {
        Future<?> edit = editor.submit(() -> transactions.executeWithoutResult(status -> {
          users.findForPolicyUpdate(owner.getId()).orElseThrow();
          locked.countDown();
          try {
            Thread.sleep(500);
          } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
          }
          vault.update(owner, id,
            new VaultService.UpdateVaultItemRequest(null, null, null, "aB2#pearC3$deF4%", null, null, null, null));
        }));
        assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();
        // The pass blocks on the owner lock until the edit commits; the edit already wrote with the data key.
        List<VaultSealMigration.Batch> pass = runPass(migrating.getBean(VaultSealMigration.class));
        edit.get(10, TimeUnit.SECONDS);
        assertThat(pass.stream().mapToInt(VaultSealMigration.Batch::migrated).sum()).isZero();
      } finally {
        editor.shutdownNow();
      }
      assertThat(vault.reveal(owner, id).password()).isEqualTo("aB2#pearC3$deF4%");
      VaultItem row = migrating.getBean(VaultItemRepository.class).findById(id).orElseThrow();
      assertThat(dataKeyId(row)).startsWith("dk:");
      assertThat(row.getDataKeySealed()).isTrue();
    }
  }

  private static void setEnvelope(String database, UUID id, byte[] envelope) throws SQLException {
    try (Connection connection = DriverManager.getConnection(url(database), "sa", "");
      PreparedStatement update = connection
        .prepareStatement("UPDATE vault_items SET envelope_bytes = ?, data_key_sealed = TRUE WHERE id = ?")) {
      update.setBytes(1, envelope);
      update.setObject(2, id);
      assertThat(update.executeUpdate()).isEqualTo(1);
    }
  }

  private static byte[] jdbcBytes(ConfigurableApplicationContext context, UUID id) {
    return context.getBean(org.springframework.jdbc.core.JdbcTemplate.class)
      .queryForObject("SELECT metadata_envelope FROM vault_items WHERE id = ?", byte[].class, id);
  }

  private static void setMetadata(String database, UUID id, byte[] metadata) throws SQLException {
    try (Connection connection = DriverManager.getConnection(url(database), "sa", "");
      PreparedStatement update = connection
        .prepareStatement("UPDATE vault_items SET metadata_envelope = ? WHERE id = ?")) {
      update.setBytes(1, metadata);
      update.setObject(2, id);
      assertThat(update.executeUpdate()).isEqualTo(1);
    }
  }

  private static void setGeneration(String database, UUID id, long generation) throws SQLException {
    try (Connection connection = DriverManager.getConnection(url(database), "sa", "");
      PreparedStatement update = connection.prepareStatement("UPDATE vault_items SET generation = ? WHERE id = ?")) {
      update.setLong(1, generation);
      update.setObject(2, id);
      assertThat(update.executeUpdate()).isEqualTo(1);
    }
  }

  private ConfigurableApplicationContext migrating(String database, Path state) {
    return run(database, state, KEY_HEX, "--keynest.keyring.enabled=true", "--keynest.vault.seal-format=v2",
      "--keynest.keyring.migration.enabled=true");
  }

  private ConfigurableApplicationContext floored(String database, Path state, String keyHex) {
    return run(database, state, keyHex, "--keynest.keyring.enabled=true", "--keynest.vault.seal-format=v2",
      "--keynest.vault.seal-floor=v2", "--keynest.keyring.legacy-floor=refuse");
  }

  private static String register(ConfigurableApplicationContext context, String name) {
    return context.getBean(TestAccounts.class).register(name + "-" + UUID.randomUUID() + "@example.invalid", ACCOUNT)
      .token();
  }

  private static UUID create(ConfigurableApplicationContext context, String token, String label, String secret) {
    UserAccount owner = context.getBean(AuthService.class).requireUser("Bearer " + token);
    return context.getBean(VaultService.class)
      .create(owner, new VaultService.CreateVaultItemRequest(label, null, null, secret, false, null, null, 14)).id();
  }

  private static void assertRevealsAll(ConfigurableApplicationContext context, Map<UUID, String> secrets,
    String... tokens) {
    VaultService vault = context.getBean(VaultService.class);
    VaultItemRepository items = context.getBean(VaultItemRepository.class);
    for (var entry : secrets.entrySet()) {
      UUID ownerId = items.findById(entry.getKey()).orElseThrow().getUserId();
      UserAccount owner = null;
      for (String token : tokens) {
        UserAccount candidate = context.getBean(AuthService.class).requireUser("Bearer " + token);
        if (candidate.getId().equals(ownerId))
          owner = candidate;
      }
      assertThat(owner).isNotNull();
      assertThat(vault.reveal(owner, entry.getKey()).password()).isEqualTo(entry.getValue());
    }
  }

  private static String dataKeyId(VaultItem row) {
    return SealV2Envelope.fromBytes(row.getEnvelopeBytes()).keyId();
  }

  /** A Seal v2 envelope under the legacy key that would open with it. */
  private static byte[] legacyEnvelope() {
    return new KeynestSeal().sealV2("rS4#legacyBytes$2".getBytes(StandardCharsets.UTF_8),
      HexFormat.of().parseHex(KEY_HEX), KEY_ID, new byte[0]).toBytes();
  }

  private static List<VaultSealMigration.Batch> runPass(VaultSealMigration runner) {
    List<VaultSealMigration.Batch> batches = new ArrayList<>();
    VaultSealMigration.Batch batch;
    do {
      batch = runner.runBatch();
      batches.add(batch);
      assertThat(batches).as("a pass must end").hasSizeLessThan(100);
    } while (!batch.passComplete());
    return batches;
  }

  private static String url(String database) {
    return "jdbc:h2:mem:" + database + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1";
  }

  private static ConfigurableApplicationContext run(String database, Path state, String keyHex, String... extra) {
    List<String> args = new ArrayList<>(List.of("--spring.datasource.url=" + url(database),
      "--keynest.vault.key-hex=" + keyHex, "--keynest.vault.key-id=" + KEY_ID, "--keynest.vault.allow-demo-key=false",
      "--keynest.rate-limit.enabled=false", "--spring.main.banner-mode=off",
      "--keynest.vault.seal-migration.batch-size=2", "--keynest.vault.seal-migration.interval-millis=3600000",
      // The keyring migration on its own; the upgrade drill rehearses it with the rollback anchor's defaults.
      "--keynest.vault.anchor.enabled=false",
      // The operator-raised floors; Manager's automatic floors (ADR-0033 T05) are covered by VaultFloorsIntegrationTest.
      "--keynest.vault.automatic-floors=false"));
    if (state != null)
      args.add("--keynest.state-dir=" + state);
    args.addAll(List.of(extra));
    return new SpringApplicationBuilder(ManagerApiApplication.class).web(WebApplicationType.NONE)
      .run(args.toArray(String[]::new));
  }

  private Path ownerOnlyDirectory(String name) throws IOException {
    Path path = Files.createDirectory(temp.resolve(name));
    Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwx------"));
    return path;
  }

}
