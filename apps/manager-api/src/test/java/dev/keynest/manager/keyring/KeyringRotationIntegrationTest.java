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
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR-0026 §3 with real starts: manual master key rotation and backup confirmation by one-time codes written to the
 * state directory and never logged, the re-wrap sweep, retirement, re-wrapping of restored rows and retention.
 */
@ExtendWith(OutputCaptureExtension.class)
class KeyringRotationIntegrationTest {

  private static final String ACCOUNT = "Synthetic master passphrase!42";
  private static final Pattern CODE_LINE = Pattern.compile("(?m)^code=([A-Z2-7]{16})$");

  @TempDir
  Path temp;

  @Test
  void manualRotationBackupConfirmationRestoredRowsAndRetention(CapturedOutput output) throws Exception {
    Path state = ownerOnlyDirectory("state");
    String database = "keyring-rotation-" + UUID.randomUUID();
    Map<UUID, String> secrets = new LinkedHashMap<>();
    List<String> tokens = new ArrayList<>();
    List<String> codesSeen = new ArrayList<>();
    String firstActive;
    String firstPending;
    Map<String, byte[]> dumpedRows;

    try (ConfigurableApplicationContext first = start(database, state)) {
      for (String name : List.of("first", "second")) {
        String token = register(first, name);
        tokens.add(token);
        secrets.put(create(first, token, name + " item", "rT5#" + name + "Rotation$8"), "rT5#" + name + "Rotation$8");
      }
      KeyringFile keyring = keyring(state);
      firstActive = keyring.active().id();
      firstPending = keyring.pending().id();
      dumpedRows = wrappedRows(first);
      assertThat(dumpedRows).hasSize(2);
    }

    // A request start writes the codes and stops; nothing changes and no code reaches the log.
    assertThatThrownBy(() -> start(database, state, "--keynest.keyring.rotate=request")).rootCause()
      .isInstanceOf(KeyringOperations.CodeIssued.class).hasMessageContaining(codeFile(state, "rotate").toString())
      .hasMessageContaining("No confirmed backup");
    String rotate = code(state, "rotate");
    String unbacked = code(state, "rotate-unbacked");
    codesSeen.addAll(List.of(rotate, unbacked));
    assertThat(mode(codeFile(state, "rotate"))).isEqualTo("rw-------");
    assertThat(mode(codeFile(state, "rotate").getParent())).isEqualTo("rwx------");
    assertThat(keyring(state).counter()).isZero();

    // Without the acknowledgement, with a wrong code, and with the codes swapped, startup is refused.
    assertThatThrownBy(() -> start(database, state, "--keynest.keyring.rotate=" + rotate)).rootCause()
      .hasMessageStartingWith("keynest.keyring.rotate refused: no confirmed backup");
    assertThatThrownBy(() -> start(database, state, "--keynest.keyring.rotate=ABCDEFGHIJKLMNOP",
      "--keynest.keyring.rotate-unbacked=" + unbacked)).rootCause()
      .hasMessageStartingWith("keynest.keyring.rotate refused: the code does not match");
    assertThatThrownBy(() -> start(database, state, "--keynest.keyring.rotate=" + unbacked,
      "--keynest.keyring.rotate-unbacked=" + rotate)).rootCause()
      .hasMessageStartingWith("keynest.keyring.rotate refused: the code does not match");
    assertThat(keyring(state).active().id()).isEqualTo(firstActive);

    // The rotation: the pending key is active, every data key moves to it, and the old key retires.
    try (ConfigurableApplicationContext rotated = start(database, state, "--keynest.keyring.rotate=" + rotate,
      "--keynest.keyring.rotate-unbacked=" + unbacked)) {
      assertRevealsAll(rotated, secrets, tokens);
      assertThat(wrappedRows(rotated).values())
        .allSatisfy(wrapped -> assertThat(VaultEnvelopeInventory.wrappingKeyId(wrapped)).isEqualTo(firstPending));
      assertThat(rotated.getBean(JdbcTemplate.class).queryForList("SELECT DISTINCT master_key_id FROM user_data_keys",
        String.class)).containsExactly(firstPending);
    }
    KeyringFile afterRotation = keyring(state);
    assertThat(afterRotation.active().id()).isEqualTo(firstPending);
    assertThat(afterRotation.counter()).isEqualTo(1);
    assertThat(key(afterRotation, firstActive).state()).isEqualTo(MasterKeyState.RETIRED);
    assertThat(key(afterRotation, firstActive).hasKeyBytes()).isTrue();
    assertThat(codeFile(state, "rotate")).doesNotExist();
    assertThat(codeFile(state, "rotate-unbacked")).doesNotExist();
    assertThat(output).contains("Master key rotated: " + firstPending + " is active and " + firstActive
      + " is retiring until every data key is re-wrapped under the new key.");

    // A code left set no longer matches.
    assertThatThrownBy(() -> start(database, state, "--keynest.keyring.rotate=" + rotate,
      "--keynest.keyring.rotate-unbacked=" + unbacked)).rootCause()
      .hasMessageStartingWith("keynest.keyring.rotate refused: the code does not match");

    // A restored database backup names the retired key: the next start re-wraps those rows, and items reveal.
    restoreRows(database, state, dumpedRows);
    try (ConfigurableApplicationContext restored = start(database, state)) {
      assertThat(wrappedRows(restored).values()).allSatisfy(
        wrapped -> assertThat(VaultEnvelopeInventory.wrappingKeyId(wrapped)).isEqualTo(afterRotation.active().id()));
      assertRevealsAll(restored, secrets, tokens);
    }
    assertThat(output).contains("Re-wrapped 2 data keys under the active master key " + firstPending + ".");

    // A backup confirmation, then a rotation that needs one code only.
    assertThatThrownBy(() -> start(database, state, "--keynest.keyring.backup-confirmed=request")).rootCause()
      .isInstanceOf(KeyringOperations.CodeIssued.class);
    String backup = code(state, "backup-confirmed");
    codesSeen.add(backup);
    try (ConfigurableApplicationContext confirmed = start(database, state,
      "--keynest.keyring.backup-confirmed=" + backup)) {
      assertRevealsAll(confirmed, secrets, tokens);
    }
    assertThat(keyring(state).pendingKeyBackedUp()).isTrue();
    assertThat(keyring(state).counter()).isEqualTo(2);
    assertThat(codeFile(state, "backup-confirmed")).doesNotExist();

    assertThatThrownBy(() -> start(database, state, "--keynest.keyring.rotate=request")).rootCause()
      .isInstanceOf(KeyringOperations.CodeIssued.class).hasMessageNotContaining("No confirmed backup");
    assertThat(codeFile(state, "rotate-unbacked")).doesNotExist();
    String second = code(state, "rotate");
    codesSeen.add(second);
    try (ConfigurableApplicationContext rotated = start(database, state, "--keynest.keyring.rotate=" + second)) {
      assertRevealsAll(rotated, secrets, tokens);
    }
    KeyringFile twice = keyring(state);
    assertThat(twice.counter()).isEqualTo(3);
    assertThat(twice.keys()).filteredOn(key -> key.state() == MasterKeyState.RETIRED).hasSize(2)
      .allSatisfy(key -> assertThat(key.hasKeyBytes()).isTrue());

    // Retention: with a zero period, retired keys nothing refers to lose their bytes; items still reveal.
    try (ConfigurableApplicationContext kept = start(database, state, "--keynest.keyring.retired-retention=0s")) {
      assertRevealsAll(kept, secrets, tokens);
    }
    KeyringFile trimmed = keyring(state);
    assertThat(trimmed.keys()).filteredOn(key -> key.state() == MasterKeyState.RETIRED).hasSize(2)
      .allSatisfy(key -> assertThat(key.hasKeyBytes()).isFalse());
    assertThat(trimmed.counter()).isEqualTo(3);
    assertThat(output).contains("Removed the key bytes of 2 retired master keys after the retention period");

    // A database restored from before both rotations now needs a keyring backup from its own time.
    restoreRows(database, state, dumpedRows);
    assertThatThrownBy(() -> start(database, state)).rootCause().hasMessageContaining("keyring refused");

    assertThat(output).contains("Keyring one-time code for rotate issued: read it from " + codeFile(state, "rotate"));
    for (String code : codesSeen)
      assertThat(output).doesNotContain(code).doesNotContain(code.toLowerCase());
    for (String secret : secrets.values())
      assertThat(output).doesNotContain(secret);
  }

  @Test
  void codeActionsNeedTheKeyring() {
    assertThatThrownBy(() -> new SpringApplicationBuilder(ManagerApiApplication.class).web(WebApplicationType.NONE)
      .run(common("keyring-off-actions-" + UUID.randomUUID(), null, "--keynest.vault.key-hex=" + "ab".repeat(32),
        "--keynest.keyring.enabled=false", "--keynest.keyring.rotate=request").toArray(String[]::new)))
      .rootCause().hasMessage("keyring code actions require keynest.keyring.enabled=true");
  }

  private static void restoreRows(String database, Path state, Map<String, byte[]> rows) {
    try (ConfigurableApplicationContext context = new SpringApplicationBuilder(ManagerApiApplication.class)
      .web(WebApplicationType.NONE)
      .run(common(database, state, "--keynest.keyring.enabled=true").toArray(String[]::new))) {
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

  private static KeyringFile keyring(Path state) throws IOException {
    return KeyringFile.decode(Files.readAllBytes(state.toRealPath().resolve("keyring/keyring.v1")));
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

  private static String mode(Path path) throws IOException {
    return PosixFilePermissions.toString(Files.getPosixFilePermissions(path));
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
      }).filter(java.util.Objects::nonNull).findFirst().orElse(null);
      assertThat(revealed).isEqualTo(entry.getValue());
    }
  }

  private static ConfigurableApplicationContext start(String database, Path state, String... extra) {
    List<String> args = common(database, state, "--keynest.keyring.enabled=true");
    args.addAll(List.of(extra));
    return new SpringApplicationBuilder(ManagerApiApplication.class).web(WebApplicationType.NONE)
      .run(args.toArray(String[]::new));
  }

  private static List<String> common(String database, Path state, String... extra) {
    List<String> args = new ArrayList<>(
      List.of("--spring.datasource.url=jdbc:h2:mem:" + database + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "--keynest.vault.key-hex=", "--keynest.vault.key-id=vault-keyring-rotation",
        "--keynest.vault.allow-demo-key=false", "--keynest.rate-limit.enabled=false", "--spring.main.banner-mode=off"));
    if (state != null)
      args.add("--keynest.state-dir=" + state);
    args.addAll(List.of(extra));
    return args;
  }

  private Path ownerOnlyDirectory(String name) throws IOException {
    Path path = Files.createDirectory(temp.resolve(name));
    Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwx------"));
    return path;
  }
}
