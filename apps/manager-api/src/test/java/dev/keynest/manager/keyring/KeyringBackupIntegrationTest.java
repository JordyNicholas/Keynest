package dev.keynest.manager.keyring;

import dev.keynest.manager.ManagerApiApplication;
import dev.keynest.manager.auth.AuthService;
import dev.keynest.manager.auth.UserAccount;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR-0026 §5 with real starts and the real key derivation: a keyring backup, a lost keyring restored from it (the
 * restore completes the rotation made after the backup), and a backup merged into a keyring whose retired key lost its
 * bytes, for a restored database. Codes and the passphrase never reach the log.
 */
@ExtendWith(OutputCaptureExtension.class)
class KeyringBackupIntegrationTest {

  private static final String ACCOUNT = "Synthetic master passphrase!42";
  private static final String PASSPHRASE = "Synthetic keyring backup passphrase 7";
  private static final Pattern CODE_LINE = Pattern.compile("(?m)^code=([A-Z2-7]{16})$");

  @TempDir
  Path temp;

  @Test
  void backupLostKeyringRestoreAndMergeForAnOlderDatabase(CapturedOutput output) throws Exception {
    Path state = ownerOnlyDirectory("state");
    Path backups = Files.createDirectory(temp.resolve("backups"));
    Path backupFile = backups.resolve("keyring.knbackup");
    Path passphrase = temp.resolve("backup-passphrase");
    Files.writeString(passphrase, PASSPHRASE + "\n");
    String database = "keyring-backup-" + UUID.randomUUID();
    Map<UUID, String> secrets = new LinkedHashMap<>();
    List<String> tokens = new ArrayList<>();
    List<String> codesSeen = new ArrayList<>();
    Map<String, byte[]> dumpedRows;

    try (ConfigurableApplicationContext first = start(database, state)) {
      for (String name : List.of("first", "second")) {
        String token = register(first, name);
        tokens.add(token);
        String secret = "bK7#" + name + "Backup$4";
        secrets.put(create(first, token, name + " item", secret), secret);
      }
      dumpedRows = wrappedRows(first);
    }
    KeyringFile original = keyring(state);
    String firstActive = original.active().id();
    String firstPending = original.pending().id();

    // The backup start writes a new owner-only file and stops; left set, the next start refuses.
    assertThatThrownBy(() -> start(database, state, "--keynest.keyring.backup=" + backupFile,
      "--keynest.keyring.backup-passphrase-file=" + passphrase)).rootCause()
      .isInstanceOf(KeyringBackups.BackupWritten.class);
    assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(backupFile))).isEqualTo("rw-------");
    assertThatThrownBy(() -> start(database, state, "--keynest.keyring.backup=" + backupFile,
      "--keynest.keyring.backup-passphrase-file=" + passphrase)).rootCause()
      .hasMessageContaining("already exists, and a backup never replaces a file");
    // The backup is not a keyring file.
    assertThatThrownBy(() -> KeyringFile.decode(Files.readAllBytes(backupFile)))
      .isInstanceOf(KeyringFileException.class);

    // A rotation after the backup: every data key moves under the backup's pending key.
    assertThatThrownBy(() -> start(database, state, "--keynest.keyring.rotate=request")).rootCause()
      .isInstanceOf(KeyringOperations.CodeIssued.class);
    String rotate = code(state, "rotate");
    String unbacked = code(state, "rotate-unbacked");
    codesSeen.addAll(List.of(rotate, unbacked));
    try (ConfigurableApplicationContext rotated = start(database, state, "--keynest.keyring.rotate=" + rotate,
      "--keynest.keyring.rotate-unbacked=" + unbacked)) {
      assertRevealsAll(rotated, secrets, tokens);
    }
    assertThat(keyring(state).active().id()).isEqualTo(firstPending);

    // The keyring file is lost: startup fails closed.
    Files.delete(keyringPath(state));
    assertThatThrownBy(() -> start(database, state)).rootCause()
      .hasMessageContaining("per-user data keys exist but there is no keyring file");

    // A wrong passphrase gives the fixed refusal.
    Path wrong = temp.resolve("wrong-passphrase");
    Files.writeString(wrong, "Another synthetic passphrase 8");
    assertThatThrownBy(() -> start(database, state, "--keynest.keyring.restore=request",
      "--keynest.keyring.restore-from=" + backupFile, "--keynest.keyring.backup-passphrase-file=" + wrong)).rootCause()
      .hasMessage(KeyringBackupFile.UNREADABLE);

    // The restore request: the backup's pending key wraps the stored data keys, so the restore completes the rotation.
    assertThatThrownBy(() -> start(database, state, "--keynest.keyring.restore=request",
      "--keynest.keyring.restore-from=" + backupFile, "--keynest.keyring.backup-passphrase-file=" + passphrase))
      .rootCause().isInstanceOf(KeyringOperations.CodeIssued.class);
    assertThat(output).contains("rotation completed from the backup's pending key: yes, master keys still missing: 0");
    String restore = code(state, "restore");
    codesSeen.add(restore);
    try (ConfigurableApplicationContext restored = start(database, state, "--keynest.keyring.restore=" + restore,
      "--keynest.keyring.restore-from=" + backupFile, "--keynest.keyring.backup-passphrase-file=" + passphrase)) {
      assertRevealsAll(restored, secrets, tokens);
    }
    KeyringFile afterRestore = keyring(state);
    assertThat(afterRestore.active().id()).isEqualTo(firstPending);
    assertThat(afterRestore.pending().id()).isNotIn(firstActive, firstPending);
    assertThat(afterRestore.epoch()).isNotEqualTo(original.epoch());
    assertThat(afterRestore.lastBackup()).isEmpty();
    assertThat(key(afterRestore, firstActive).state()).isEqualTo(MasterKeyState.RETIRED);
    assertThat(codeFile(state, "restore")).doesNotExist();

    // Left set, the restore code no longer matches.
    assertThatThrownBy(() -> start(database, state, "--keynest.keyring.restore=" + restore,
      "--keynest.keyring.restore-from=" + backupFile, "--keynest.keyring.backup-passphrase-file=" + passphrase))
      .rootCause().hasMessageStartingWith("keynest.keyring.restore refused: the code does not match");

    // Retention removes the old key's bytes; a database backup from before the rotation then needs the keyring backup.
    try (ConfigurableApplicationContext kept = start(database, state, "--keynest.keyring.retired-retention=0s")) {
      assertRevealsAll(kept, secrets, tokens);
    }
    assertThat(key(keyring(state), firstActive).hasKeyBytes()).isFalse();
    restoreRows(database, state, dumpedRows);
    assertThatThrownBy(() -> start(database, state)).rootCause().hasMessageContaining("keyring refused");

    // The merge: the current keyring keeps its keys, and the backup gives the old key its bytes back.
    assertThatThrownBy(() -> start(database, state, "--keynest.keyring.restore=request",
      "--keynest.keyring.restore-from=" + backupFile, "--keynest.keyring.backup-passphrase-file=" + passphrase))
      .rootCause().isInstanceOf(KeyringOperations.CodeIssued.class);
    assertThat(output).contains("1 removed key bytes restored");
    String merge = code(state, "restore");
    codesSeen.add(merge);
    String activeBeforeMerge = keyring(state).active().id();
    try (ConfigurableApplicationContext merged = start(database, state, "--keynest.keyring.restore=" + merge,
      "--keynest.keyring.restore-from=" + backupFile, "--keynest.keyring.backup-passphrase-file=" + passphrase)) {
      assertRevealsAll(merged, secrets, tokens);
      assertThat(wrappedRows(merged).values())
        .allSatisfy(wrapped -> assertThat(VaultEnvelopeInventory.wrappingKeyId(wrapped)).isEqualTo(activeBeforeMerge));
    }
    assertThat(keyring(state).active().id()).isEqualTo(activeBeforeMerge);

    for (String code : codesSeen)
      assertThat(output).doesNotContain(code).doesNotContain(code.toLowerCase());
    assertThat(output).doesNotContain(PASSPHRASE);
    for (String secret : secrets.values())
      assertThat(output).doesNotContain(secret);
  }

  private static void restoreRows(String database, Path state, Map<String, byte[]> rows) {
    try (ConfigurableApplicationContext context = start(database, state)) {
      JdbcTemplate jdbc = context.getBean(JdbcTemplate.class);
      rows.forEach(
        (id, wrapped) -> jdbc.update("UPDATE user_data_keys SET wrapped_key = ? WHERE data_key_id = ?", wrapped, id));
    }
  }

  private static Map<String, byte[]> wrappedRows(ConfigurableApplicationContext context) {
    Map<String, byte[]> rows = new LinkedHashMap<>();
    context.getBean(JdbcTemplate.class).query("SELECT data_key_id, wrapped_key FROM user_data_keys", rs -> {
      rows.put(rs.getString(1), rs.getBytes(2));
    });
    return rows;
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

  private static String code(Path state, String action) throws IOException {
    Matcher matcher = CODE_LINE.matcher(Files.readString(codeFile(state, action)));
    assertThat(matcher.find()).isTrue();
    return matcher.group(1);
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
    List<String> tokens) {
    VaultService vault = context.getBean(VaultService.class);
    AuthService auth = context.getBean(AuthService.class);
    List<UserAccount> owners = tokens.stream().map(token -> auth.requireUser("Bearer " + token)).toList();
    for (var entry : secrets.entrySet()) {
      String revealed = owners.stream().map(owner -> {
        try {
          return vault.reveal(owner, entry.getKey()).password();
        } catch (RuntimeException e) {
          return null;
        }
      }).filter(Objects::nonNull).findFirst().orElse(null);
      assertThat(revealed).isEqualTo(entry.getValue());
    }
  }

  private static ConfigurableApplicationContext start(String database, Path state, String... extra) {
    List<String> args = new ArrayList<>(
      List.of("--spring.datasource.url=jdbc:h2:mem:" + database + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "--keynest.vault.key-hex=", "--keynest.vault.key-id=vault-keyring-backup",
        "--keynest.vault.allow-demo-key=false", "--keynest.rate-limit.enabled=false", "--spring.main.banner-mode=off",
        "--keynest.state-dir=" + state, "--keynest.keyring.enabled=true"));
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
