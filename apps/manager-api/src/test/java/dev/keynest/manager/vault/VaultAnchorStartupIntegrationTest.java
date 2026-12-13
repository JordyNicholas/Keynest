package dev.keynest.manager.vault;

import dev.keynest.manager.ManagerApiApplication;
import dev.keynest.manager.anchor.AnchorItemState;
import dev.keynest.manager.anchor.AnchorLog;
import dev.keynest.manager.anchor.AnchorRecord;
import dev.keynest.manager.anchor.AnchorState;
import dev.keynest.manager.auth.UserAccount;
import dev.keynest.manager.auth.UserAccountRepository;
import dev.keynest.manager.keyring.KeyringRuntime;
import dev.keynest.manager.testing.TestAccounts;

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
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR-0025 §2 and D21 with real starts: the anchor follows the keyring, startup verifies every log, refuses items
 * without a log, and reconciles the pending records a crash left with the committed rows.
 */
@ExtendWith(OutputCaptureExtension.class)
class VaultAnchorStartupIntegrationTest {

  @TempDir
  Path temp;

  @Test
  void withTheKeyringOffTheAnchorIsOffAndAskingForItRefusesStartup(CapturedOutput output) {
    try (ConfigurableApplicationContext context = keyringOff(database())) {
      assertThat(context.getBean(VaultAnchor.class).enabled()).isFalse();
      assertThat(output).contains("Rollback detection is off: the rollback anchor needs the keyring");
    }
    assertThatThrownBy(() -> keyringOff(database(), "--keynest.vault.anchor.enabled=true"))
      .hasStackTraceContaining(VaultAnchor.KEYRING_OFF);
  }

  @Test
  void withTheKeyringOnTheAnchorIsOffUntilEnabled(CapturedOutput output) throws IOException {
    try (ConfigurableApplicationContext context = start(database(), directory("default"))) {
      assertThat(context.getBean(VaultAnchor.class).enabled()).isFalse();
      assertThat(output).contains("Rollback detection is off: keynest.vault.anchor.enabled is not true");
    }
  }

  @Test
  void itemsWithoutALogRefuseStartup() throws IOException {
    String database = database();
    Path state = directory("missing");
    try (ConfigurableApplicationContext context = start(database, state)) {
      UserAccount owner = user(context);
      create(context, owner, "Before the anchor");
    }

    assertThatThrownBy(() -> start(database, state, "--keynest.vault.anchor.enabled=true"))
      .hasStackTraceContaining(VaultAnchor.MISSING_LOGS.formatted(1));
  }

  @Test
  void itemsCreatedChangedOrDeletedWhileTheAnchorWasOffRefuseStartup() throws IOException {
    for (String change : List.of("create", "rename", "delete")) {
      String database = database();
      Path state = directory("off-then-on-" + change);
      UserAccount owner;
      UUID id;
      try (ConfigurableApplicationContext context = start(database, state, "--keynest.vault.anchor.enabled=true")) {
        owner = user(context);
        id = create(context, owner, "Anchored");
      }
      try (ConfigurableApplicationContext context = start(database, state)) {
        VaultService vault = context.getBean(VaultService.class);
        switch (change) {
          case "create" -> create(context, owner, "While off");
          case "rename" -> vault.update(owner, id,
            new VaultService.UpdateVaultItemRequest("Renamed", null, null, null, null, null, null, null));
          default -> vault.delete(owner, id);
        }
      }

      VaultAnchor.Mismatch kind = switch (change) {
        case "create" -> VaultAnchor.Mismatch.UNKNOWN;
        case "rename" -> VaultAnchor.Mismatch.CHANGED;
        default -> VaultAnchor.Mismatch.MISSING;
      };
      assertThatThrownBy(() -> start(database, state, "--keynest.vault.anchor.enabled=true")).as(change)
        .hasStackTraceContaining(stale(kind));
    }
  }

  @Test
  void aRowRolledBackBehindTheAnchorRefusesStartup() throws IOException {
    String database = database();
    Path state = directory("rolled-back");
    try (ConfigurableApplicationContext context = start(database, state, "--keynest.vault.anchor.enabled=true")) {
      UserAccount owner = user(context);
      UUID id = create(context, owner, "Original");
      JdbcTemplate jdbc = context.getBean(JdbcTemplate.class);
      byte[] before = jdbc.queryForObject("SELECT envelope_bytes FROM vault_items WHERE id = ?", byte[].class, id);
      context.getBean(VaultService.class).update(owner, id,
        new VaultService.UpdateVaultItemRequest("Original", null, null, "Gx8!rT5#wQ2$kL7&mZ", null, null, null, null));
      jdbc.update("UPDATE vault_items SET envelope_bytes = ?, generation = 1 WHERE id = ?", before, id);
    }

    assertThatThrownBy(() -> start(database, state, "--keynest.vault.anchor.enabled=true"))
      .hasStackTraceContaining(stale(VaultAnchor.Mismatch.OLDER));
  }

  /** The startup refusal for one mismatch of {@code kind}: counts per kind only, every kind named. */
  private static String stale(VaultAnchor.Mismatch kind) {
    return VaultAnchor.STALE.formatted(VaultAnchor.summary(java.util.Map.of(kind, 1L)));
  }

  @Test
  void aCleanRunOfEveryWritePathStartsAgain() throws IOException {
    String database = database();
    Path state = directory("clean");
    UUID owner;
    try (ConfigurableApplicationContext context = start(database, state, "--keynest.vault.anchor.enabled=true")) {
      UserAccount account = user(context);
      owner = account.getId();
      VaultService vault = context.getBean(VaultService.class);
      UUID kept = create(context, account, "Kept");
      UUID removed = create(context, account, "Removed");
      vault.update(account, kept, new VaultService.UpdateVaultItemRequest("Kept, renamed", "https://example.test/kept",
        "someone@example.test", "Gx8!rT5#wQ2$kL7&mZ", null, 45, 3, null));
      vault.update(account, kept, new VaultService.UpdateVaultItemRequest("Kept, renamed", "https://example.test/kept",
        "someone@example.test", null, null, 45, 3, null));
      vault.delete(account, removed);
    }

    try (ConfigurableApplicationContext context = start(database, state, "--keynest.vault.anchor.enabled=true")) {
      assertThat(context.getBean(VaultAnchor.class).enabled()).isTrue();
      AnchorState anchored = log(context).load(owner).orElseThrow();
      assertThat(anchored.intents()).isEmpty();
      assertThat(anchored.items()).hasSize(1);
    }
  }

  @Test
  void startupResolvesPendingRecordsAgainstTheCommittedRows() throws IOException {
    String database = database();
    Path state = directory("crash");
    UUID owner;
    UUID committed;
    UUID neverCommitted = UUID.randomUUID();
    UUID notDeleted;
    AnchorItemState committedNext;
    try (ConfigurableApplicationContext context = start(database, state, "--keynest.vault.anchor.enabled=true")) {
      UserAccount account = user(context);
      owner = account.getId();
      committed = create(context, account, "Committed");
      notDeleted = create(context, account, "Not deleted");
      JdbcTemplate jdbc = context.getBean(JdbcTemplate.class);
      AnchorLog log = log(context);
      // A crash after step 2 of a rename, after step 1 of a create, and after step 1 of a delete.
      jdbc.update("UPDATE vault_items SET label = ? WHERE id = ?", "Committed, renamed", committed);
      committedNext = row(jdbc, committed);
      AnchorState anchored = log.load(owner).orElseThrow();
      log.append(anchored,
        List.of(new AnchorRecord.Pending(committed, committedNext),
          new AnchorRecord.Pending(neverCommitted, new AnchorItemState(1, new byte[32], new byte[32])),
          new AnchorRecord.Delete(notDeleted)));
    }

    try (ConfigurableApplicationContext context = start(database, state, "--keynest.vault.anchor.enabled=true")) {
      AnchorState reconciled = log(context).load(owner).orElseThrow();
      assertThat(reconciled.intents()).isEmpty();
      assertThat(reconciled.item(committed)).contains(committedNext);
      assertThat(reconciled.item(neverCommitted)).isEmpty();
      assertThat(reconciled.item(notDeleted)).contains(row(context.getBean(JdbcTemplate.class), notDeleted));
    }
  }

  @Test
  void aPendingRecordThatMatchesNeitherStateRefusesStartup() throws IOException {
    String database = database();
    Path state = directory("mismatch");
    try (ConfigurableApplicationContext context = start(database, state, "--keynest.vault.anchor.enabled=true")) {
      UserAccount account = user(context);
      UUID id = create(context, account, "Original");
      AnchorLog log = log(context);
      log.append(log.load(account.getId()).orElseThrow(),
        List.of(new AnchorRecord.Pending(id, new AnchorItemState(2, new byte[32], new byte[32]))));
      context.getBean(JdbcTemplate.class).update("UPDATE vault_items SET label = ? WHERE id = ?", "Elsewhere", id);
    }

    assertThatThrownBy(() -> start(database, state, "--keynest.vault.anchor.enabled=true"))
      .hasStackTraceContaining(VaultAnchor.MISMATCH);
  }

  private static AnchorItemState row(JdbcTemplate jdbc, UUID id) {
    return jdbc.query("SELECT " + VaultAnchorRow.COLUMNS + " FROM vault_items WHERE id = ?",
      (row, number) -> VaultAnchorRow.read(row).state(), id).getFirst();
  }

  private static AnchorLog log(ConfigurableApplicationContext context) {
    return context.getBean(KeyringRuntime.class).anchorLog().orElseThrow();
  }

  private static UserAccount user(ConfigurableApplicationContext context) {
    return context.getBean(UserAccountRepository.class).save(
      TestAccounts.account(UUID.randomUUID(), UUID.randomUUID() + "@example.test", "fixture-hash", Instant.now()));
  }

  private static UUID create(ConfigurableApplicationContext context, UserAccount owner, String label) {
    return context.getBean(VaultService.class).create(owner, new VaultService.CreateVaultItemRequest(label,
      "https://example.test/" + label.length(), "someone@example.test", null, true, null, null, null)).id();
  }

  private static String database() {
    return "vault-anchor-" + UUID.randomUUID();
  }

  private static ConfigurableApplicationContext start(String database, Path state, String... extra) {
    List<String> args = common(database, "--keynest.keyring.enabled=true", "--keynest.vault.key-hex=",
      "--keynest.state-dir=" + state);
    args.addAll(List.of(extra));
    return run(args);
  }

  private static ConfigurableApplicationContext keyringOff(String database, String... extra) {
    List<String> args = common(database, "--keynest.keyring.enabled=false",
      "--keynest.vault.key-hex=" + "ab".repeat(32));
    args.addAll(List.of(extra));
    return run(args);
  }

  private static ConfigurableApplicationContext run(List<String> args) {
    return new SpringApplicationBuilder(ManagerApiApplication.class).web(WebApplicationType.NONE)
      .run(args.toArray(String[]::new));
  }

  private static List<String> common(String database, String... extra) {
    List<String> args = new ArrayList<>(
      List.of("--spring.datasource.url=jdbc:h2:mem:" + database + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "--keynest.vault.key-id=vault-anchor-startup", "--keynest.vault.allow-demo-key=false",
        "--keynest.rate-limit.enabled=false", "--spring.main.banner-mode=off"));
    args.addAll(List.of(extra));
    return args;
  }

  private Path directory(String name) throws IOException {
    Path path = Files.createDirectory(temp.resolve(name));
    Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwx------"));
    return path;
  }
}
