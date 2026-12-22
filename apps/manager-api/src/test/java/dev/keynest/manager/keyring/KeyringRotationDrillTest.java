package dev.keynest.manager.keyring;

import dev.keynest.manager.ManagerApiApplication;
import dev.keynest.manager.anchor.AnchorLog;
import dev.keynest.manager.auth.AuthService;
import dev.keynest.manager.auth.UserAccount;
import dev.keynest.manager.state.StateDirectory;
import dev.keynest.manager.state.StateDirectoryLocation;
import dev.keynest.manager.testing.TestAccounts;
import dev.keynest.manager.vault.VaultAnchor;
import dev.keynest.manager.vault.VaultDataKeyReseal;
import dev.keynest.manager.vault.VaultItemRepository;
import dev.keynest.manager.vault.VaultSealMigration;
import dev.keynest.manager.vault.VaultService;
import dev.keynest.seal.SealV2Envelope;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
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
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR-0026 §6, the rotation drill, with real API starts and the default keyring settings:
 *
 * <ol>
 * <li>create items;</li>
 * <li>back up the database and the keyring;</li>
 * <li>confirm the backup;</li>
 * <li>rotate the master key;</li>
 * <li>rotate a data key, at the encryption threshold and then by code for one user, with the background reseal moving
 * the items and deleting the retiring keys;</li>
 * <li>restore the older database backup;</li>
 * <li>re-anchor: the start refuses the older rows with a confirmation code, and the next start with that code accepts the
 * database as it is now (ADR-0025 §4);</li>
 * <li>reveal every item.</li>
 * </ol>
 *
 * The two rollback variants restore the keyring backup as well: merged onto the newer keyring after the old key's bytes
 * were removed, and onto no keyring at all, which completes the rotation. These three run with the rollback anchor on,
 * so the rotation re-signs its logs (ADR-0026 §3 step 3). In the drill the older database has older and missing items,
 * which step 7 re-anchors; the variants change no item after the backup, so their older database matches the anchor
 * and needs no re-anchor. The upgrade drill, which is also the rollback anchor's rehearsal (ADR-0025 evidence §4),
 * moves an installation on the environment key to the keyring and the anchor with their defaults, confirms the first
 * anchor with its code, migrates to data keys, raises the three floors, then restores a database backup from before the
 * migration with the floors lowered and re-anchors. Every item reveals in each, and no code, passphrase or secret
 * reaches the log. The operator page
 * (docs/operators/keyring.md, "The rotation drill") repeats this by hand.
 */
@ExtendWith(OutputCaptureExtension.class)
class KeyringRotationDrillTest {

  private static final String ACCOUNT = "Synthetic master passphrase!42";
  private static final String PASSPHRASE = "Synthetic keyring drill passphrase 9";
  private static final String KEY_HEX = "5c".repeat(32);
  private static final String KEY_ID = "vault-keyring-drill";
  private static final Pattern CODE_LINE = Pattern.compile("(?m)^code=([A-Z2-7]{16})$");

  @TempDir
  Path temp;

  private final List<String> codesSeen = new ArrayList<>();

  /** Where steps 1 to 4 leave an installation. */
  private record Drilled(String database, Path state, Path databaseBackup, Path keyringBackup, Path passphrase,
    Map<UUID, String> secrets, List<String> tokens, String firstActive, String firstPending) {
  }

  @Test
  void rotationDrill(CapturedOutput output) throws Exception {
    Drilled drill = createBackUpConfirmAndRotate();

    // 5. Rotate a data key: the write that crosses the threshold already uses the new key.
    UUID later;
    UUID ownerId;
    Map<UUID, String> all = new LinkedHashMap<>(drill.secrets());
    try (ConfigurableApplicationContext running = start(drill)) {
      UserAccount owner = owner(running, drill.tokens().getFirst());
      ownerId = owner.getId();
      JdbcTemplate jdbc = running.getBean(JdbcTemplate.class);
      String before = jdbc.queryForObject(
        "SELECT data_key_id FROM user_data_keys WHERE user_id = ? AND state = 'active'", String.class, owner.getId());
      // The counter is bookkeeping, not authenticated: setting it is how the drill reaches 2^28 encryptions.
      assertThat(jdbc.update("UPDATE user_data_keys SET encryption_count = ? WHERE data_key_id = ?",
        VaultKeys.ENCRYPTION_THRESHOLD, before)).isEqualTo(1);
      later = create(running, drill.tokens().getFirst(), "After the backup", "dR3#afterBackup$6");
      String after = dataKeyId(running, later);
      assertThat(after).startsWith("dk:").isNotEqualTo(before);
      assertThat(jdbc.queryForObject("SELECT state FROM user_data_keys WHERE data_key_id = ?", String.class, before))
        .isEqualTo("retiring");
      all.put(later, "dR3#afterBackup$6");
      assertRevealsAll(running, all, drill.tokens());

      // The background reseal moves the user's older items to the new key, then deletes the retiring key.
      runResealPass(running.getBean(VaultDataKeyReseal.class));
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM user_data_keys WHERE data_key_id = ?", Long.class, before))
        .isZero();
      assertThat(ownerKeyIds(running, ownerId)).containsOnly(after);
      assertRevealsAll(running, all, drill.tokens());
    }

    // 5b. Rotate the same user's data key by code: a request start writes the code for that user and stops.
    assertThatThrownBy(
      () -> start(drill, "--keynest.keyring.rotate-data-keys=request", "--keynest.keyring.scope=" + ownerId))
      .rootCause().isInstanceOf(KeyringOperations.CodeIssued.class);
    String rotateDataKeys = code(drill.state(), "rotate-data-keys");
    assertThat(Files.readString(codeFile(drill.state(), "rotate-data-keys"))).contains("scope=" + ownerId);
    try (ConfigurableApplicationContext rotated = start(drill, "--keynest.keyring.rotate-data-keys=" + rotateDataKeys,
      "--keynest.keyring.scope=" + ownerId)) {
      String retiring = rotated.getBean(JdbcTemplate.class).queryForObject(
        "SELECT data_key_id FROM user_data_keys WHERE user_id = ? AND state = 'retiring'", String.class, ownerId);
      runResealPass(rotated.getBean(VaultDataKeyReseal.class));
      assertThat(ownerKeyIds(rotated, ownerId)).hasSize(1).doesNotContain(retiring);
      assertThat(rotated.getBean(JdbcTemplate.class)
        .queryForObject("SELECT COUNT(*) FROM user_data_keys WHERE user_id = ?", Long.class, ownerId)).isOne();
      assertRevealsAll(rotated, all, drill.tokens());

      // 6. Restore the older database backup, from before the rotations.
      restoreDatabase(rotated, drill.databaseBackup());
    }
    assertThat(codeFile(drill.state(), "rotate-data-keys")).doesNotExist();

    // 7. Re-anchor: the older rows differ from the anchor, so the start refuses with a confirmation code; the start with
    // that code accepts the database as it is now. 8. Every item from the backup reveals: the start re-wraps the
    // restored data keys under the active master key, whose predecessor still has its bytes.
    String active = keyring(drill.state()).active().id();
    assertThat(active).isEqualTo(drill.firstPending());
    try (ConfigurableApplicationContext restored = reanchor(drill, () -> start(drill))) {
      assertRevealsAll(restored, drill.secrets(), drill.tokens());
      assertThat(restored.getBean(VaultItemRepository.class).findById(later)).isEmpty();
      assertThat(wrappedRows(restored).values())
        .allSatisfy(wrapped -> assertThat(VaultEnvelopeInventory.wrappingKeyId(wrapped)).isEqualTo(active));
    }
    assertNothingSecretLogged(output, drill);
  }

  @Test
  void rollbackMergesTheKeyringBackupOntoTheNewerKeyring(CapturedOutput output) throws Exception {
    Drilled drill = createBackUpConfirmAndRotate();

    // Retention removes the old key's bytes; the older database backup then needs the keyring backup.
    try (ConfigurableApplicationContext kept = start(drill, "--keynest.keyring.retired-retention=0s")) {
      assertRevealsAll(kept, drill.secrets(), drill.tokens());
      assertThat(key(keyring(drill.state()), drill.firstActive()).hasKeyBytes()).isFalse();
      restoreDatabase(kept, drill.databaseBackup());
    }
    assertThatThrownBy(() -> start(drill)).rootCause()
      .hasMessage("keyring refused: stored data keys are wrapped with a master key this keyring does not have; "
        + "restore the keyring backup that belongs to this database");

    String active = keyring(drill.state()).active().id();
    try (ConfigurableApplicationContext merged = restoreKeyringBackup(drill)) {
      assertRevealsAll(merged, drill.secrets(), drill.tokens());
      assertThat(wrappedRows(merged).values())
        .allSatisfy(wrapped -> assertThat(VaultEnvelopeInventory.wrappingKeyId(wrapped)).isEqualTo(active));
    }
    KeyringFile after = keyring(drill.state());
    assertThat(after.active().id()).isEqualTo(active);
    assertThat(key(after, drill.firstActive()).hasKeyBytes()).isTrue();
    assertNothingSecretLogged(output, drill);
  }

  @Test
  void rollbackWithALostKeyringCompletesTheRotationFromTheBackup(CapturedOutput output) throws Exception {
    Drilled drill = createBackUpConfirmAndRotate();

    Files.delete(keyringPath(drill.state()));
    assertThatThrownBy(() -> start(drill)).rootCause()
      .hasMessageContaining("per-user data keys exist but there is no keyring file");

    try (ConfigurableApplicationContext restored = restoreKeyringBackup(drill)) {
      assertRevealsAll(restored, drill.secrets(), drill.tokens());
      // Then the older database backup too: its rows still name the retired key, which kept its bytes.
      restoreDatabase(restored, drill.databaseBackup());
    }
    assertThat(output).contains("rotation completed from the backup's pending key: yes, master keys still missing: 0, "
      + "rollback anchor logs whose master key is still missing: 0.");
    try (ConfigurableApplicationContext rolledBack = start(drill)) {
      assertRevealsAll(rolledBack, drill.secrets(), drill.tokens());
      assertThat(wrappedRows(rolledBack).values()).allSatisfy(
        wrapped -> assertThat(VaultEnvelopeInventory.wrappingKeyId(wrapped)).isEqualTo(drill.firstPending()));
    }
    KeyringFile after = keyring(drill.state());
    assertThat(after.active().id()).isEqualTo(drill.firstPending());
    assertThat(after.pending().id()).isNotIn(drill.firstActive(), drill.firstPending());
    assertThat(key(after, drill.firstActive()).state()).isEqualTo(MasterKeyState.RETIRED);
    assertNothingSecretLogged(output, drill);
  }

  /**
   * The upgrade drill, which is also the rollback anchor's rehearsal (ADR-0025 required evidence §4): real API starts
   * through the upgrade, its confirmation code, the migration, a database backup restore, the refusal, the re-anchor,
   * the migration again, the floors and a reveal of every item. Everything after the keyring-off era runs with the
   * default anchor setting.
   */
  @Test
  void upgradeDrillRestoresADatabaseBackupFromBeforeTheMigrationWithTheFloorsLowered(CapturedOutput output)
    throws Exception {
    Path state = ownerOnlyDirectory("upgrade-state");
    Path databaseBackup = temp.resolve("pre-migration.sql");
    String database = "keyring-upgrade-drill-" + UUID.randomUUID();
    Map<UUID, String> secrets = new LinkedHashMap<>();
    List<String> tokens = new ArrayList<>();

    // An installation on the environment key, keyring off, with one Seal v1 item and two Seal v2 items. With the
    // keyring off the anchor is off too, and the default setting does not refuse.
    try (ConfigurableApplicationContext off = upgrade(database, state, "--keynest.keyring.enabled=false",
      "--keynest.vault.seal-format=v1")) {
      tokens.add(register(off, "first"));
      secrets.put(create(off, tokens.getFirst(), "Old format", "uP2#priorFormat$5"), "uP2#priorFormat$5");
    }
    try (ConfigurableApplicationContext off = upgrade(database, state, "--keynest.keyring.enabled=false",
      "--keynest.vault.seal-format=v2")) {
      tokens.add(register(off, "second"));
      secrets.put(create(off, tokens.get(1), "Second user", "uP7#secondUser$3"), "uP7#secondUser$3");
      secrets.put(create(off, tokens.get(1), "Third entry", "uP4#thirdEntry$8"), "uP4#thirdEntry$8");
      off.getBean(JdbcTemplate.class).execute("SCRIPT TO '" + databaseBackup + "'");
    }

    // The upgrade: the keyring and the anchor on (the defaults). The first start finds three items it cannot vouch
    // for and refuses with a code; the start with that code makes the database the first anchor.
    String first = refusedCode(state, () -> upgrade(database, state, "--keynest.vault.seal-format=v2").close(),
      "unknown=3");
    try (ConfigurableApplicationContext anchored = upgrade(database, state, "--keynest.vault.seal-format=v2",
      "--keynest.vault.anchor.reanchor=" + first)) {
      assertThat(anchored.getBean(VaultAnchor.class).enabled()).isTrue();
      assertRevealsAll(anchored, secrets, tokens);
    }

    // The migration, recorded in the anchor, then the Seal floor, the item AAD floor and the legacy floor.
    try (ConfigurableApplicationContext migrating = upgrade(database, state, "--keynest.vault.seal-format=v2",
      "--keynest.keyring.migration.enabled=true")) {
      runPass(migrating.getBean(VaultSealMigration.class));
      assertThat(migrating.getBean(VaultItemRepository.class).countDataKeyMigrationPending()).isZero();
    }
    try (ConfigurableApplicationContext floored = floored(database, state)) {
      assertRevealsAll(floored, secrets, tokens);
      assertThat(floored.getBean(VaultItemRepository.class).findAll())
        .allSatisfy(row -> assertThat(SealV2Envelope.fromBytes(row.getEnvelopeBytes()).keyId()).startsWith("dk:"))
        // The migration seals each item's metadata too, on item AAD v3 (ADR-0035).
        .allSatisfy(row -> assertThat(row.getAadVersion()).isEqualTo(3));
      restoreDatabase(floored, databaseBackup);
    }

    // The restored rows use the legacy key again: the raised legacy floor refuses to start.
    assertThatThrownBy(() -> floored(database, state)).rootCause()
      .hasMessage("keynest.keyring.legacy-floor=refuse refused: 3 vault items or second-factor secrets "
        + "still use the legacy key; finish the migration with keynest.keyring.migration.enabled=true first");

    // With the floors lowered, the anchor refuses the restored rows, which are older than it; the start with the new
    // code accepts them, and every item reveals.
    String restored = refusedCode(state, () -> upgrade(database, state, "--keynest.vault.seal-format=v2").close(),
      "older=3");
    assertThat(restored).isNotEqualTo(first);
    try (ConfigurableApplicationContext lowered = upgrade(database, state, "--keynest.vault.seal-format=v2",
      "--keynest.vault.anchor.reanchor=" + restored)) {
      assertRevealsAll(lowered, secrets, tokens);
    }
    // Migrating again and raising the floors again ends where the upgrade did, and needs no further code.
    try (ConfigurableApplicationContext migrating = upgrade(database, state, "--keynest.vault.seal-format=v2",
      "--keynest.keyring.migration.enabled=true")) {
      runPass(migrating.getBean(VaultSealMigration.class));
    }
    try (ConfigurableApplicationContext floored = floored(database, state)) {
      assertThat(floored.getBean(VaultAnchor.class).enabled()).isTrue();
      assertRevealsAll(floored, secrets, tokens);
    }
    assertThat(state.toRealPath().resolve("anchor/codes/reanchor.code")).doesNotExist();
    assertThat(output).doesNotContain(KEY_HEX);
    assertNoMasterKeyLogged(output, state);
    for (String secret : secrets.values())
      assertThat(output).doesNotContain(secret);
    for (String code : List.of(first, restored))
      assertThat(output).doesNotContain(code).doesNotContain(code.toLowerCase(Locale.ROOT));
  }

  /**
   * A start the anchor refuses with a confirmation code: the refusal names the {@code kind} count, and the code is read
   * from the state directory, never the log.
   */
  private static String refusedCode(Path state, ThrowingCallable refused, String kind) throws IOException {
    assertThatThrownBy(refused).rootCause()
      .hasMessageStartingWith("rollback anchor refused: the database differs from the anchor (")
      .hasMessageContaining(kind);
    Matcher matcher = CODE_LINE.matcher(Files.readString(state.toRealPath().resolve("anchor/codes/reanchor.code")));
    assertThat(matcher.find()).isTrue();
    return matcher.group(1);
  }

  /** Steps 1 to 4 on a new installation with the default keyring settings and no environment key. */
  private Drilled createBackUpConfirmAndRotate() throws Exception {
    Path state = ownerOnlyDirectory("state-" + UUID.randomUUID());
    Path backups = Files.createDirectory(temp.resolve("backups-" + UUID.randomUUID()));
    Path databaseBackup = backups.resolve("database.sql");
    Path keyringBackup = backups.resolve("keyring.knbackup");
    Path passphrase = backups.resolve("passphrase");
    Files.writeString(passphrase, PASSPHRASE + "\n");
    Map<UUID, String> secrets = new LinkedHashMap<>();
    List<String> tokens = new ArrayList<>();
    Drilled drill = new Drilled("keyring-drill-" + UUID.randomUUID(), state, databaseBackup, keyringBackup, passphrase,
      secrets, tokens, null, null);

    // 1. Create items, and 2. back up the database.
    try (ConfigurableApplicationContext first = start(drill)) {
      for (String name : List.of("first", "second")) {
        String token = register(first, name);
        tokens.add(token);
        for (int i = 0; i < 2; i++) {
          String secret = "dK" + (i + 2) + "#" + name + "Rotate$" + (i + 4);
          secrets.put(create(first, token, name + " item " + i, secret), secret);
        }
      }
      assertRevealsAll(first, secrets, tokens);
      assertThat(wrappedRows(first)).hasSize(2);
      first.getBean(JdbcTemplate.class).execute("SCRIPT TO '" + databaseBackup + "'");
    }
    KeyringFile created = keyring(state);
    assertThat(created.legacy()).isEmpty();

    // 2. Back up the keyring.
    assertThatThrownBy(() -> start(drill, "--keynest.keyring.backup=" + keyringBackup,
      "--keynest.keyring.backup-passphrase-file=" + passphrase)).rootCause()
      .isInstanceOf(KeyringBackups.BackupWritten.class);

    // 3. Confirm the backup.
    assertThatThrownBy(() -> start(drill, "--keynest.keyring.backup-confirmed=request")).rootCause()
      .isInstanceOf(KeyringOperations.CodeIssued.class);
    String confirm = code(state, "backup-confirmed");
    try (ConfigurableApplicationContext confirmed = start(drill, "--keynest.keyring.backup-confirmed=" + confirm)) {
      assertThat(keyring(state).lastBackup()).isPresent();
    }

    // 4. Rotate the master key: the confirmed backup holds the pending key, so one code is enough.
    assertThatThrownBy(() -> start(drill, "--keynest.keyring.rotate=request")).rootCause()
      .isInstanceOf(KeyringOperations.CodeIssued.class);
    assertThat(codeFile(state, "rotate-unbacked")).doesNotExist();
    String rotate = code(state, "rotate");
    try (ConfigurableApplicationContext rotated = start(drill, "--keynest.keyring.rotate=" + rotate)) {
      assertRevealsAll(rotated, secrets, tokens);
      assertThat(wrappedRows(rotated).values()).allSatisfy(
        wrapped -> assertThat(VaultEnvelopeInventory.wrappingKeyId(wrapped)).isEqualTo(created.pending().id()));
    }
    KeyringFile rotatedKeyring = keyring(state);
    assertThat(rotatedKeyring.active().id()).isEqualTo(created.pending().id());
    assertThat(key(rotatedKeyring, created.active().id()).state()).isEqualTo(MasterKeyState.RETIRED);
    assertThat(key(rotatedKeyring, created.active().id()).hasKeyBytes()).isTrue();
    // The rotation re-signed both users' anchor logs under the new key, so the old key could retire in the same start.
    assertThat(anchorLogKeys(state, rotatedKeyring)).hasSize(2)
      .allSatisfy((user, keyId) -> assertThat(keyId).isEqualTo(created.pending().id()));
    return new Drilled(drill.database(), state, databaseBackup, keyringBackup, passphrase, secrets, tokens,
      created.active().id(), created.pending().id());
  }

  /** The two starts of a keyring restore; the second is returned running. */
  private ConfigurableApplicationContext restoreKeyringBackup(Drilled drill) throws IOException {
    assertThatThrownBy(
      () -> start(drill, "--keynest.keyring.restore=request", "--keynest.keyring.restore-from=" + drill.keyringBackup(),
        "--keynest.keyring.backup-passphrase-file=" + drill.passphrase()))
      .rootCause().isInstanceOf(KeyringOperations.CodeIssued.class);
    String restore = code(drill.state(), "restore");
    return start(drill, "--keynest.keyring.restore=" + restore,
      "--keynest.keyring.restore-from=" + drill.keyringBackup(),
      "--keynest.keyring.backup-passphrase-file=" + drill.passphrase());
  }

  private static void restoreDatabase(ConfigurableApplicationContext running, Path backup) {
    dev.keynest.manager.testing.RestoreWhileRunning.restore(running.getBean(JdbcTemplate.class), backup);
  }

  private void assertNothingSecretLogged(CapturedOutput output, Drilled drill) throws IOException {
    for (String code : codesSeen)
      assertThat(output).doesNotContain(code).doesNotContain(code.toLowerCase());
    assertThat(output).doesNotContain(PASSPHRASE);
    for (String secret : drill.secrets().values())
      assertThat(output).doesNotContain(secret);
    assertNoMasterKeyLogged(output, drill.state());
  }

  /** No master key in the current keyring file, which holds every key the drill made, reaches the log. */
  private static void assertNoMasterKeyLogged(CapturedOutput output, Path state) throws IOException {
    int checked = 0;
    for (MasterKey key : keyring(state).keys()) {
      if (!key.hasKeyBytes())
        continue;
      byte[] bytes = key.keyCopy();
      try {
        String hex = HexFormat.of().formatHex(bytes);
        assertThat(output).doesNotContain(hex).doesNotContain(hex.toUpperCase(Locale.ROOT))
          .doesNotContain(Base64.getEncoder().encodeToString(bytes))
          .doesNotContain(Base64.getUrlEncoder().withoutPadding().encodeToString(bytes));
        checked++;
      } finally {
        Arrays.fill(bytes, (byte) 0);
      }
    }
    assertThat(checked).isGreaterThanOrEqualTo(2);
  }

  private static Map<String, byte[]> wrappedRows(ConfigurableApplicationContext context) {
    Map<String, byte[]> rows = new LinkedHashMap<>();
    context.getBean(JdbcTemplate.class).query("SELECT data_key_id, wrapped_key FROM user_data_keys", rs -> {
      rows.put(rs.getString(1), rs.getBytes(2));
    });
    return rows;
  }

  private static String dataKeyId(ConfigurableApplicationContext context, UUID item) {
    return SealV2Envelope
      .fromBytes(context.getBean(VaultItemRepository.class).findById(item).orElseThrow().getEnvelopeBytes()).keyId();
  }

  private static Path keyringPath(Path state) throws IOException {
    return state.toRealPath().resolve("keyring/keyring.v1");
  }

  private static KeyringFile keyring(Path state) throws IOException {
    return KeyringFile.decode(Files.readAllBytes(keyringPath(state)));
  }

  private static MasterKey key(KeyringFile keyring, String id) {
    return keyring.keys().stream().filter(key -> key.id().equals(id)).findFirst().orElseThrow();
  }

  private static Path codeFile(Path state, String action) throws IOException {
    return state.toRealPath().resolve("keyring/codes/" + action + ".code");
  }

  private String code(Path state, String action) throws IOException {
    Matcher matcher = CODE_LINE.matcher(Files.readString(codeFile(state, action)));
    assertThat(matcher.find()).isTrue();
    codesSeen.add(matcher.group(1));
    return matcher.group(1);
  }

  private static String register(ConfigurableApplicationContext context, String name) {
    return context.getBean(TestAccounts.class).register(name + "-" + UUID.randomUUID() + "@example.invalid", ACCOUNT)
      .token();
  }

  private static UserAccount owner(ConfigurableApplicationContext context, String token) {
    return context.getBean(AuthService.class).requireUser("Bearer " + token);
  }

  private static UUID create(ConfigurableApplicationContext context, String token, String label, String secret) {
    return context.getBean(VaultService.class).create(owner(context, token),
      new VaultService.CreateVaultItemRequest(label, null, null, secret, false, null, null, 14)).id();
  }

  private static void assertRevealsAll(ConfigurableApplicationContext context, Map<UUID, String> secrets,
    List<String> tokens) {
    VaultService vault = context.getBean(VaultService.class);
    VaultItemRepository items = context.getBean(VaultItemRepository.class);
    Map<UUID, UserAccount> owners = new LinkedHashMap<>();
    for (String token : tokens) {
      UserAccount account = owner(context, token);
      owners.put(account.getId(), account);
    }
    for (var entry : secrets.entrySet()) {
      UserAccount owner = owners.get(items.findById(entry.getKey()).orElseThrow().getUserId());
      assertThat(owner).isNotNull();
      assertThat(vault.reveal(owner, entry.getKey()).password()).isEqualTo(entry.getValue());
    }
  }

  /** Runs data key reseal batches until a pass ends, as the scheduler would. */
  /** Runs two reseal passes: the first moves the items, the second deletes the keys the first found unused. */
  private static void runResealPass(VaultDataKeyReseal reseal) {
    for (int pass = 0; pass < 2; pass++) {
      int batches = 0;
      while (!reseal.runBatch().passComplete())
        if (++batches == 100)
          throw new AssertionError("a reseal pass must end");
    }
  }

  /** The data key IDs the envelopes of {@code userId}'s items name. */
  private static Set<String> ownerKeyIds(ConfigurableApplicationContext context, UUID userId) {
    return context.getBean(VaultItemRepository.class).findAll().stream().filter(item -> item.getUserId().equals(userId))
      .map(item -> SealV2Envelope.fromBytes(item.getEnvelopeBytes()).keyId()).collect(Collectors.toSet());
  }

  private static List<VaultSealMigration.Batch> runPass(VaultSealMigration runner) {
    List<VaultSealMigration.Batch> batches = new ArrayList<>();
    VaultSealMigration.Batch batch;
    do {
      batch = runner.runBatch();
      batches.add(batch);
      assertThat(batches).as("a pass must end").hasSizeLessThan(100);
    } while (!batch.passComplete());
    assertThat(batch.remaining()).isZero();
    return batches;
  }

  /** A start with the default keyring settings and no environment key: a new installation. */
  private static ConfigurableApplicationContext start(Drilled drill, String... extra) {
    List<String> args = new ArrayList<>(
      List.of("--spring.datasource.url=jdbc:h2:mem:" + drill.database() + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "--keynest.vault.key-hex=", "--keynest.vault.allow-demo-key=false", "--keynest.rate-limit.enabled=false",
        "--spring.main.banner-mode=off", "--keynest.state-dir=" + drill.state(),
        "--keynest.vault.seal-migration.batch-size=2", "--keynest.keyring.reseal.interval-millis=3600000",
        "--keynest.vault.anchor.enabled=true"));
    args.addAll(List.of(extra));
    return new SpringApplicationBuilder(ManagerApiApplication.class).web(WebApplicationType.NONE)
      .run(args.toArray(String[]::new));
  }

  /**
   * Step 7, re-anchoring: {@code refused} is a start after a database restore, which the anchor refuses with a
   * confirmation code for the older rows. The start with that code accepts the database as it is now, and is returned
   * running.
   */
  private ConfigurableApplicationContext reanchor(Drilled drill, ThrowingCallable refused) throws IOException {
    assertThatThrownBy(refused).rootCause()
      .hasMessageStartingWith("rollback anchor refused: the database differs from the anchor (")
      .hasMessageFindingMatch("older=[1-9]").hasMessageFindingMatch("missing=[1-9]");
    Matcher matcher = CODE_LINE
      .matcher(Files.readString(drill.state().toRealPath().resolve("anchor/codes/reanchor.code")));
    assertThat(matcher.find()).isTrue();
    String code = matcher.group(1);
    codesSeen.add(code);
    ConfigurableApplicationContext reanchored = start(drill, "--keynest.vault.anchor.reanchor=" + code);
    assertThat(drill.state().toRealPath().resolve("anchor/codes/reanchor.code")).doesNotExist();
    return reanchored;
  }

  /** The master key each anchor log names, read from the state directory while no API holds it. */
  private static Map<UUID, String> anchorLogKeys(Path state, KeyringFile keyring) {
    try (StateDirectory directory = StateDirectory.open(new StateDirectoryLocation(state, false))) {
      return new AnchorLog(directory, new KeyringFileAnchorKeys(keyring)).namedKeys();
    }
  }

  /** A start of an upgraded installation, still with its environment key. */
  private static ConfigurableApplicationContext upgrade(String database, Path state, String... extra) {
    List<String> args = new ArrayList<>(
      List.of("--spring.datasource.url=jdbc:h2:mem:" + database + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "--keynest.vault.key-hex=" + KEY_HEX, "--keynest.vault.key-id=" + KEY_ID,
        "--keynest.vault.allow-demo-key=false", "--keynest.rate-limit.enabled=false", "--spring.main.banner-mode=off",
        "--keynest.state-dir=" + state, "--keynest.vault.seal-migration.batch-size=2",
        "--keynest.vault.seal-migration.interval-millis=3600000", "--keynest.keyring.reseal.interval-millis=3600000",
        // The operator-raised floors of the upgrade drill; Manager's automatic floors (ADR-0033 T05) have their own test.
        "--keynest.vault.automatic-floors=false"));
    args.addAll(List.of(extra));
    return new SpringApplicationBuilder(ManagerApiApplication.class).web(WebApplicationType.NONE)
      .run(args.toArray(String[]::new));
  }

  private static ConfigurableApplicationContext floored(String database, Path state) {
    return upgrade(database, state, "--keynest.vault.seal-format=v2", "--keynest.vault.seal-floor=v2",
      "--keynest.vault.aad-floor=v2", "--keynest.keyring.legacy-floor=refuse");
  }

  private Path ownerOnlyDirectory(String name) throws IOException {
    Path path = Files.createDirectory(temp.resolve(name));
    Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwx------"));
    return path;
  }
}
