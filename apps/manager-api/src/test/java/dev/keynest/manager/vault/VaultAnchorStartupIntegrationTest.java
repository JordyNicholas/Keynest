package dev.keynest.manager.vault;

import dev.keynest.manager.ManagerApiApplication;
import dev.keynest.manager.anchor.AnchorItemState;
import dev.keynest.manager.anchor.AnchorLog;
import dev.keynest.manager.anchor.AnchorLogException;
import dev.keynest.manager.anchor.AnchorMasterKeys;
import dev.keynest.manager.anchor.AnchorRecord;
import dev.keynest.manager.anchor.AnchorState;
import dev.keynest.manager.auth.UserAccount;
import dev.keynest.manager.auth.UserAccountRepository;
import dev.keynest.manager.keyring.KeyringRuntime;
import dev.keynest.manager.state.StateDirectory;
import dev.keynest.manager.state.StateDirectoryLocation;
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
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR-0025 §2, §4 and D21 with real starts: the anchor follows the keyring, startup verifies every log, reconciles the
 * pending records a crash left with the committed rows, and refuses rows it cannot vouch for with a one-time code that
 * a confirmed start, and only one with the same differences, turns into the anchor.
 */
@ExtendWith(OutputCaptureExtension.class)
class VaultAnchorStartupIntegrationTest {

  /** The anchor is on by default with the keyring; these steps stand for writes made while it was off. */
  private static final String OFF = "--keynest.vault.anchor.enabled=false";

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
  void withTheKeyringOnTheAnchorIsOnUnlessSwitchedOff(CapturedOutput output) throws IOException {
    try (ConfigurableApplicationContext context = start(database(), directory("default"))) {
      assertThat(context.getBean(VaultAnchor.class).enabled()).isTrue();
      assertThat(output).contains("Rollback anchor on: 0 user logs verified");
    }
    // A blank setting, as the Compose files pass it, is the default too.
    try (ConfigurableApplicationContext context = start(database(), directory("blank"),
      "--keynest.vault.anchor.enabled=")) {
      assertThat(context.getBean(VaultAnchor.class).enabled()).isTrue();
    }
    try (ConfigurableApplicationContext context = start(database(), directory("off"), OFF)) {
      assertThat(context.getBean(VaultAnchor.class).enabled()).isFalse();
      assertThat(output).contains("Rollback detection is off: keynest.vault.anchor.enabled=false");
    }
  }

  @Test
  void anExistingInstallationGetsItsFirstAnchorOnlyWithTheCode(CapturedOutput output) throws IOException {
    String database = database();
    Path state = directory("first-anchor");
    UUID owner;
    UUID id;
    try (ConfigurableApplicationContext context = start(database, state, OFF)) {
      UserAccount account = user(context);
      owner = account.getId();
      id = create(context, account, "Before the anchor");
    }

    String summary = summary(VaultAnchor.Mismatch.UNKNOWN, 1, 1, 0);
    assertThatThrownBy(() -> start(database, state, "--keynest.vault.anchor.enabled=true"))
      .hasStackTraceContaining(VaultAnchor.REFUSED.formatted(summary, codeFile(state)));
    String code = code(state);
    assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(codeFile(state)))).isEqualTo("rw-------");
    assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(codeFile(state).getParent())))
      .isEqualTo("rwx------");

    // A wrong code refuses and leaves the same code, since nothing changed.
    String wrong = code.charAt(0) == 'A' ? "B" + code.substring(1) : "A" + code.substring(1);
    assertThatThrownBy(
      () -> start(database, state, "--keynest.vault.anchor.enabled=true", "--keynest.vault.anchor.reanchor=" + wrong))
      .hasStackTraceContaining(VaultAnchor.WRONG_CODE.formatted(summary, codeFile(state)));
    assertThat(code(state)).isEqualTo(code);

    try (ConfigurableApplicationContext context = start(database, state, "--keynest.vault.anchor.enabled=true",
      "--keynest.vault.anchor.reanchor=" + code.toLowerCase(java.util.Locale.ROOT))) {
      assertThat(context.getBean(VaultAnchor.class).enabled()).isTrue();
      AnchorState anchored = log(context).load(owner).orElseThrow();
      assertThat(anchored.items()).containsOnlyKeys(id);
      assertThat(anchored.item(id)).contains(row(context.getBean(JdbcTemplate.class), id));
      assertThat(anchored.lastSequence()).isZero();
      assertThat(codeFile(state)).doesNotExist();
      // The anchored item reads as usual.
      assertThat(context.getBean(VaultService.class)
        .get(context.getBean(UserAccountRepository.class).findById(owner).orElseThrow(), id).label())
        .isEqualTo("Before the anchor");
    }
    assertThat(output).contains("action=VAULT_ANCHOR_REANCHOR outcome=SUCCESS http_status=0 users=1 items=1 "
      + "users_without_log=1 unverifiable_logs=0 older=0 newer=0 changed=0 unknown=1 missing=0");
    assertThat(output).contains("Rollback anchor re-anchored: the database as it is now is the anchor for 1 users");
    assertThat(output).contains(codeFile(state).toString()).doesNotContain(code).doesNotContain(wrong);

    // The next start needs nothing, and a code left in the settings refuses rather than being ignored.
    try (ConfigurableApplicationContext context = start(database, state, "--keynest.vault.anchor.enabled=true")) {
      assertThat(context.getBean(VaultAnchor.class).enabled()).isTrue();
    }
    assertThatThrownBy(
      () -> start(database, state, "--keynest.vault.anchor.enabled=true", "--keynest.vault.anchor.reanchor=" + code))
      .hasStackTraceContaining(VaultAnchor.NOTHING_TO_REANCHOR);
  }

  @Test
  void aNewInstallationStartsWithoutACodeAndABlankSettingIsNone() throws IOException {
    String database = database();
    Path state = directory("new");
    try (ConfigurableApplicationContext context = start(database, state, "--keynest.vault.anchor.enabled=true",
      "--keynest.vault.anchor.reanchor= ")) {
      assertThat(context.getBean(VaultAnchor.class).enabled()).isTrue();
      create(context, user(context), "First");
    }
    try (ConfigurableApplicationContext context = start(database, state, "--keynest.vault.anchor.enabled=true")) {
      assertThat(context.getBean(VaultAnchor.class).enabled()).isTrue();
    }
    assertThat(codeFile(state)).doesNotExist();
  }

  @Test
  void aDatabaseChangeAfterTheRefusedStartIsNotAcceptedWithItsCode() throws IOException {
    String database = database();
    Path state = directory("changed-between");
    UUID id;
    try (ConfigurableApplicationContext context = start(database, state, OFF)) {
      id = create(context, user(context), "Before the anchor");
    }
    assertThatThrownBy(() -> start(database, state, "--keynest.vault.anchor.enabled=true"))
      .hasStackTraceContaining("rollback anchor refused");
    String code = code(state);
    try (ConfigurableApplicationContext context = start(database, state, OFF)) {
      context.getBean(JdbcTemplate.class).update("UPDATE vault_items SET label = ? WHERE id = ?", "Changed after", id);
    }

    assertThatThrownBy(
      () -> start(database, state, "--keynest.vault.anchor.enabled=true", "--keynest.vault.anchor.reanchor=" + code))
      .hasStackTraceContaining(
        VaultAnchor.WRONG_CODE.formatted(summary(VaultAnchor.Mismatch.UNKNOWN, 1, 1, 0), codeFile(state)));
    String next = code(state);
    assertThat(next).isNotEqualTo(code);
    try (ConfigurableApplicationContext context = start(database, state, "--keynest.vault.anchor.enabled=true",
      "--keynest.vault.anchor.reanchor=" + next)) {
      assertThat(context.getBean(VaultAnchor.class).enabled()).isTrue();
    }
  }

  @Test
  void anUnverifiableLogIsRebuiltAndOtherUsersKeepTheirLogs() throws IOException {
    String database = database();
    Path state = directory("unverifiable");
    UUID kept;
    UUID lost;
    UUID lostItem;
    byte[] keptLog;
    try (ConfigurableApplicationContext context = start(database, state, "--keynest.vault.anchor.enabled=true")) {
      UserAccount keeper = user(context);
      kept = keeper.getId();
      create(context, keeper, "Kept");
      UserAccount other = user(context);
      lost = other.getId();
      lostItem = create(context, other, "Lost key");
    }
    keptLog = Files.readAllBytes(logFile(state, kept));
    // The other user's log, rewritten under a master key this keyring does not hold.
    try (StateDirectory directory = StateDirectory.open(new StateDirectoryLocation(state.toRealPath(), false))) {
      new AnchorLog(directory, new UnknownKey()).replace(lost, 9, Map.of());
    }

    String summary = summary(VaultAnchor.Mismatch.UNKNOWN, 1, 0, 1);
    assertThatThrownBy(() -> start(database, state, "--keynest.vault.anchor.enabled=true"))
      .hasStackTraceContaining(VaultAnchor.REFUSED.formatted(summary, codeFile(state)));
    try (ConfigurableApplicationContext context = start(database, state, "--keynest.vault.anchor.enabled=true",
      "--keynest.vault.anchor.reanchor=" + code(state))) {
      AnchorState rebuilt = log(context).load(lost).orElseThrow();
      assertThat(rebuilt.items()).containsOnlyKeys(lostItem);
      assertThat(rebuilt.masterKeyId()).isNotEqualTo(UnknownKey.ID);
    }
    assertThat(Files.readAllBytes(logFile(state, kept))).isEqualTo(keptLog);
  }

  @Test
  void aTamperedLogRefusesWithoutACode() throws IOException {
    String database = database();
    Path state = directory("tampered");
    UUID owner;
    try (ConfigurableApplicationContext context = start(database, state, "--keynest.vault.anchor.enabled=true")) {
      UserAccount account = user(context);
      owner = account.getId();
      create(context, account, "Anchored");
    }
    byte[] bytes = Files.readAllBytes(logFile(state, owner));
    // Never a zero: a final frame that ends in one reads as a torn write, not as tampering.
    bytes[bytes.length - 1] = (byte) (bytes[bytes.length - 1] == 1 ? 2 : bytes[bytes.length - 1] ^ 1);
    Files.write(logFile(state, owner), bytes);

    assertThatThrownBy(() -> start(database, state, "--keynest.vault.anchor.enabled=true"))
      .hasStackTraceContaining(AnchorLogException.Reason.TAMPERED.message());
    assertThat(codeFile(state)).doesNotExist();
  }

  @Test
  void aCodeIsIgnoredWhileTheAnchorIsOff(CapturedOutput output) throws IOException {
    try (ConfigurableApplicationContext context = start(database(), directory("off-with-code"), OFF,
      "--keynest.vault.anchor.reanchor=AAAAAAAAAAAAAAAA")) {
      assertThat(context.getBean(VaultAnchor.class).enabled()).isFalse();
    }
    assertThat(output).contains("keynest.vault.anchor.reanchor is ignored while the rollback anchor is off");
  }

  @Test
  void itemsCreatedChangedOrDeletedWhileTheAnchorWasOffRefuseStartup() throws IOException {
    for (String change : List.of("create", "rename", "delete", "delete-permanently")) {
      String database = database();
      Path state = directory("off-then-on-" + change);
      UserAccount owner;
      UUID id;
      try (ConfigurableApplicationContext context = start(database, state, "--keynest.vault.anchor.enabled=true")) {
        owner = user(context);
        id = create(context, owner, "Anchored");
      }
      try (ConfigurableApplicationContext context = start(database, state, OFF)) {
        VaultService vault = context.getBean(VaultService.class);
        switch (change) {
          case "create" -> create(context, owner, "While off");
          case "rename" -> vault.update(owner, id,
            new VaultService.UpdateVaultItemRequest("Renamed", null, null, null, null, null, null, null));
          case "delete" -> vault.delete(owner, id);
          default -> {
            vault.delete(owner, id);
            context.getBean(VaultBatchDeleteService.class).deletePermanently(owner.getId(), List.of(id), () -> {
            });
          }
        }
      }

      VaultAnchor.Mismatch kind = switch (change) {
        case "create" -> VaultAnchor.Mismatch.UNKNOWN;
        // ADR-0035 §1: a rename is a new generation.
        case "rename" -> VaultAnchor.Mismatch.NEWER;
        // ADR-0036 §5: moving to Recently deleted changes the details at the same generation.
        case "delete" -> VaultAnchor.Mismatch.CHANGED;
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
    // After a deliberate database restore, the code accepts the older row as the truth.
    try (ConfigurableApplicationContext context = start(database, state, "--keynest.vault.anchor.enabled=true",
      "--keynest.vault.anchor.reanchor=" + code(state))) {
      JdbcTemplate jdbc = context.getBean(JdbcTemplate.class);
      UUID id = jdbc.queryForObject("SELECT id FROM vault_items", UUID.class);
      UUID owner = jdbc.queryForObject("SELECT user_id FROM vault_items", UUID.class);
      AnchorState anchored = log(context).load(owner).orElseThrow();
      assertThat(anchored.item(id)).contains(row(jdbc, id));
      assertThat(anchored.item(id).orElseThrow().generation()).isEqualTo(1);
      // The snapshot continues the old log's numbering: create (pending, commit), update (pending, commit) after the
      // first snapshot at 0.
      assertThat(anchored.lastSequence()).isEqualTo(5);
    }
  }

  /** The startup refusal for one mismatch of {@code kind}: counts per kind only, every kind named. */
  private static String stale(VaultAnchor.Mismatch kind) {
    return "rollback anchor refused: the database differs from the anchor (" + summary(kind, 1, 0, 0) + ")";
  }

  /** The counts a refused start names: rows per kind, users without a log, unverifiable logs. */
  private static String summary(VaultAnchor.Mismatch kind, long rows, int noLog, int unverifiable) {
    return VaultAnchor.summary(Map.of(kind, rows)) + "; users without a log=" + noLog + ", unverifiable logs="
      + unverifiable;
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
      // ADR-0036: the removed item is in Recently deleted, so the anchor still holds it.
      assertThat(anchored.items()).hasSize(2);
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

    // The row matches neither the anchored state nor the pending record's: it needs the code like any other.
    assertThatThrownBy(() -> start(database, state, "--keynest.vault.anchor.enabled=true"))
      .hasStackTraceContaining(stale(VaultAnchor.Mismatch.CHANGED));
    try (ConfigurableApplicationContext context = start(database, state, "--keynest.vault.anchor.enabled=true",
      "--keynest.vault.anchor.reanchor=" + code(state))) {
      JdbcTemplate jdbc = context.getBean(JdbcTemplate.class);
      UUID owner = jdbc.queryForObject("SELECT user_id FROM vault_items", UUID.class);
      AnchorState anchored = log(context).load(owner).orElseThrow();
      assertThat(anchored.intents()).isEmpty();
      assertThat(anchored.items().values())
        .containsExactly(row(jdbc, jdbc.queryForObject("SELECT id FROM vault_items", UUID.class)));
    }
  }

  private static Path codeFile(Path state) throws IOException {
    return state.toRealPath().resolve("anchor/codes/reanchor.code");
  }

  private static Path logFile(Path state, UUID user) throws IOException {
    return state.toRealPath().resolve("anchor/users/" + user + ".log");
  }

  /** The code a refused start wrote, read back from its file. */
  private static String code(Path state) throws IOException {
    return Files.readAllLines(codeFile(state)).stream().filter(line -> line.startsWith("code=")).findFirst()
      .orElseThrow().substring("code=".length());
  }

  /** Master keys this keyring does not hold: a log written under them cannot be verified. */
  private static final class UnknownKey implements AnchorMasterKeys {
    static final String ID = "mk:" + "f".repeat(32);

    @Override
    public String activeKeyId() {
      return ID;
    }

    @Override
    public Optional<byte[]> keyCopy(String masterKeyId) {
      return ID.equals(masterKeyId) ? Optional.of(new byte[32]) : Optional.empty();
    }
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
