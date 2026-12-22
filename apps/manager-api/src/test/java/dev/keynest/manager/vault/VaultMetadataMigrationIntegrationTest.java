package dev.keynest.manager.vault;

import static org.assertj.core.api.Assertions.assertThat;

import dev.keynest.manager.ManagerApiApplication;
import dev.keynest.manager.auth.UserAccount;
import dev.keynest.manager.auth.UserAccountRepository;
import dev.keynest.manager.testing.TestAccounts;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * ADR-0035 §6 and §7 across restarts of one installation, with the keyring on: items an earlier release wrote with plain
 * metadata are sealed by the metadata job, which then raises the metadata floor; the plain-again mode writes them back
 * plain, with item AAD v2 and the anchor's v1 details, removes the floor, and the anchor still agrees at every start.
 */
@ExtendWith(OutputCaptureExtension.class)
class VaultMetadataMigrationIntegrationTest {
  private static final String PLAIN = "--keynest.vault.metadata=plain";

  @TempDir
  Path temp;

  @Test
  void itemsAreSealedByTheJobAndWrittenBackPlainForTheWayBack(CapturedOutput output) throws IOException {
    String database = "vault-metadata-" + UUID.randomUUID();
    Path state = directory("state");
    UserAccount owner;
    List<UUID> ids = new ArrayList<>();

    // 1. Items with plain metadata, as an earlier release writes them (the plain mode writes the same rows).
    try (
      ConfigurableApplicationContext earlier = start(database, state, PLAIN, "--keynest.vault.anchor.enabled=true")) {
      owner = user(earlier);
      for (String label : List.of("Bank", "Mail", "Shop"))
        ids.add(create(earlier, owner, label));
      for (UUID id : ids)
        assertPlain(earlier, id);
    }

    // 2. This release: the job seals every item, and with none left raises the metadata floor.
    try (ConfigurableApplicationContext sealed = start(database, state, "--keynest.vault.anchor.enabled=true")) {
      VaultMetadataMigration.Batch batch = runAll(sealed);
      assertThat(batch.remaining()).isZero();
      JdbcTemplate jdbc = sealed.getBean(JdbcTemplate.class);
      for (UUID id : ids) {
        Map<String, Object> row = row(jdbc, id);
        assertThat(row.get("label")).isNull();
        assertThat(row.get("url")).isNull();
        assertThat(row.get("username")).isNull();
        assertThat(row.get("metadata_envelope")).isNotNull();
        assertThat(row.get("aad_version")).isEqualTo(VaultItemAad.VERSION_ITEM_V3);
        assertThat(row.get("generation")).isEqualTo(2L);
      }
      assertThat(Files.exists(state.resolve("vault-metadata-floor"))).isTrue();
      assertReads(sealed, owner, ids);
    }
    assertThat(output).contains("Metadata sealing complete").contains("raised the metadata floor");

    // A restart checks every row against the anchor, which recorded the sealed rows' v2 details.
    try (ConfigurableApplicationContext restarted = start(database, state, "--keynest.vault.anchor.enabled=true")) {
      assertReads(restarted, owner, ids);
    }

    // 3. The way back: the plain mode removes the floor and writes every item back plain.
    try (ConfigurableApplicationContext plain = start(database, state, PLAIN, "--keynest.vault.anchor.enabled=true")) {
      assertThat(Files.exists(state.resolve("vault-metadata-floor"))).isFalse();
      assertThat(runAll(plain).remaining()).isZero();
      for (UUID id : ids)
        assertPlain(plain, id);
      assertReads(plain, owner, ids);
    }
    assertThat(output).contains("Metadata written back plain").contains("the previous release may start");

    // 4. What the previous release reads: the plain columns, item AAD v2 with the full policy ID, and the anchor's v1
    // details, which it recomputes from those columns. A start in the plain mode checks all three.
    try (
      ConfigurableApplicationContext previous = start(database, state, PLAIN, "--keynest.vault.anchor.enabled=true")) {
      JdbcTemplate jdbc = previous.getBean(JdbcTemplate.class);
      for (UUID id : ids) {
        VaultAnchorRow stored = jdbc.query("SELECT " + VaultAnchorRow.COLUMNS + " FROM vault_items WHERE id = ?",
          result -> {
            result.next();
            return VaultAnchorRow.read(result);
          }, id);
        assertThat(new String(stored.details(), 0, VaultAnchorRow.DETAILS_LABEL.length(),
          java.nio.charset.StandardCharsets.US_ASCII)).isEqualTo(VaultAnchorRow.DETAILS_LABEL);
      }
      assertReads(previous, owner, ids);
    }
  }

  @Test
  void theMetadataFloorRefusesPlainRowsUntilAutomaticFloorsAreSwitchedOff() throws IOException {
    String database = "vault-metadata-floor-" + UUID.randomUUID();
    Path state = directory("floor");
    UserAccount owner;
    UUID planted = UUID.randomUUID();
    try (ConfigurableApplicationContext sealed = start(database, state, "--keynest.vault.anchor.enabled=false")) {
      owner = user(sealed);
      UUID id = create(sealed, owner, "Sealed");
      assertThat(runAll(sealed).remaining()).isZero();
      assertThat(Files.exists(state.resolve("vault-metadata-floor"))).isTrue();
      // An older database restored on purpose: a row with plain metadata on item AAD v2.
      JdbcTemplate jdbc = sealed.getBean(JdbcTemplate.class);
      jdbc.update("INSERT INTO vault_items (id, user_id, label, url, username, envelope_bytes, policy_id, aad_version, "
        + "notify_before_days, created_at, updated_at, generation, kind) SELECT ?, user_id, 'Older', NULL, NULL, "
        + "envelope_bytes, 'keynest.default.v1', 2, 14, created_at, updated_at, 1, kind FROM vault_items WHERE id = ?",
        planted, id);
      assertThat(sealed.getBean(VaultService.class).get(owner, planted).unavailableReason())
        .isEqualTo(VaultService.VaultItemView.METADATA_UNREADABLE);
    }
    try (ConfigurableApplicationContext ignored = start(database, state, "--keynest.vault.anchor.enabled=false",
      "--keynest.vault.automatic-floors=false")) {
      assertThat(ignored.getBean(VaultService.class).get(owner, planted).label()).isEqualTo("Older");
    }
  }

  @Test
  void thePlainModeRemovesTheMetadataFloorEvenWithAutomaticFloorsOff() throws IOException {
    String database = "vault-metadata-floor-plain-" + UUID.randomUUID();
    Path state = directory("floor-plain");
    UserAccount owner;
    UUID id;
    try (ConfigurableApplicationContext sealed = start(database, state, "--keynest.vault.anchor.enabled=false")) {
      owner = user(sealed);
      id = create(sealed, owner, "Round trip");
      assertThat(runAll(sealed).remaining()).isZero();
      assertThat(Files.exists(state.resolve("vault-metadata-floor"))).isTrue();
    }
    try (ConfigurableApplicationContext plain = start(database, state, PLAIN, "--keynest.vault.anchor.enabled=false",
      "--keynest.vault.automatic-floors=false")) {
      assertThat(Files.exists(state.resolve("vault-metadata-floor"))).isFalse();
      assertThat(runAll(plain).remaining()).isZero();
      assertPlain(plain, id);
    }
    // Back to the sealed mode: the rows written back plain are read and sealed again, not refused.
    try (ConfigurableApplicationContext sealed = start(database, state, "--keynest.vault.anchor.enabled=false")) {
      assertThat(sealed.getBean(VaultService.class).get(owner, id).label()).isEqualTo("Round trip");
      assertThat(runAll(sealed).remaining()).isZero();
      assertThat(sealed.getBean(VaultItemRepository.class).findById(id).orElseThrow().getMetadataEnvelope())
        .isNotNull();
    }
  }

  private static VaultMetadataMigration.Batch runAll(ConfigurableApplicationContext context) {
    VaultMetadataMigration migration = context.getBean(VaultMetadataMigration.class);
    VaultMetadataMigration.Batch batch;
    do {
      batch = migration.runBatch();
    } while (!batch.passComplete());
    assertThat(batch.failed()).isZero();
    return batch;
  }

  private static void assertPlain(ConfigurableApplicationContext context, UUID id) {
    Map<String, Object> row = row(context.getBean(JdbcTemplate.class), id);
    assertThat(row.get("label")).isNotNull();
    assertThat(row.get("url")).isEqualTo("https://example.test/" + row.get("label"));
    assertThat(row.get("username")).isEqualTo("someone@example.test");
    assertThat(row.get("policy_id")).isEqualTo("keynest.default.v1");
    assertThat(row.get("metadata_envelope")).isNull();
    assertThat(row.get("aad_version")).isEqualTo(VaultItemAad.VERSION_ITEM_V2);
  }

  private static void assertReads(ConfigurableApplicationContext context, UserAccount owner, List<UUID> ids) {
    VaultService vault = context.getBean(VaultService.class);
    for (UUID id : ids) {
      VaultService.VaultItemView view = vault.get(owner, id);
      assertThat(view.unavailable()).isFalse();
      assertThat(view.url()).isEqualTo("https://example.test/" + view.label());
      assertThat(vault.reveal(owner, id).password()).isNotBlank();
    }
  }

  private static Map<String, Object> row(JdbcTemplate jdbc, UUID id) {
    return jdbc.queryForMap("SELECT label, url, username, policy_id, metadata_envelope, aad_version, generation "
      + "FROM vault_items WHERE id = ?", id);
  }

  private static UserAccount user(ConfigurableApplicationContext context) {
    return context.getBean(UserAccountRepository.class).save(
      TestAccounts.account(UUID.randomUUID(), UUID.randomUUID() + "@example.test", "fixture-hash", Instant.now()));
  }

  private static UUID create(ConfigurableApplicationContext context, UserAccount owner, String label) {
    return context.getBean(VaultService.class).create(owner, new VaultService.CreateVaultItemRequest(label,
      "https://example.test/" + label, "someone@example.test", null, true, null, null, null)).id();
  }

  private static ConfigurableApplicationContext start(String database, Path state, String... extra) {
    List<String> args = new ArrayList<>(
      List.of("--spring.datasource.url=jdbc:h2:mem:" + database + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "--keynest.vault.key-id=vault-metadata", "--keynest.vault.allow-demo-key=false",
        "--keynest.rate-limit.enabled=false", "--spring.main.banner-mode=off", "--keynest.keyring.enabled=true",
        "--keynest.vault.key-hex=", "--keynest.state-dir=" + state));
    args.addAll(List.of(extra));
    return new SpringApplicationBuilder(ManagerApiApplication.class).web(WebApplicationType.NONE)
      .run(args.toArray(String[]::new));
  }

  private Path directory(String name) throws IOException {
    Path path = Files.createDirectory(temp.resolve(name));
    Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwx------"));
    return path;
  }
}
