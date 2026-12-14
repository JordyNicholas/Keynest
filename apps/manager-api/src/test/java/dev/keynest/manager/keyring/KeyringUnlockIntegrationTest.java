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

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR-0026 §2, unlock at startup, with real starts and the real key derivation: locking an existing keyring file by
 * one-time code, starts with a missing, wrong or right secret, a rotation in unlock mode, a change of secret, and the
 * way back to the default mode. Codes and secrets never reach the log, and the master keys are never in the file in the
 * clear.
 */
@ExtendWith(OutputCaptureExtension.class)
class KeyringUnlockIntegrationTest {

  private static final String ACCOUNT = "Synthetic master passphrase!42";
  private static final String FIRST_SECRET = "Synthetic unlock secret number one";
  private static final String SECOND_SECRET = "Synthetic unlock secret number two";
  private static final Pattern CODE_LINE = Pattern.compile("(?m)^code=([A-Z2-7]{16})$");

  @TempDir
  Path temp;

  @Test
  void lockStartRotateChangeTheSecretAndUnlockAgain(CapturedOutput output) throws Exception {
    Path state = ownerOnlyDirectory("state");
    Path first = secretFile("first-secret", FIRST_SECRET + "\n");
    Path second = secretFile("second-secret", SECOND_SECRET);
    String database = "keyring-unlock-" + UUID.randomUUID();
    List<String> codesSeen = new ArrayList<>();
    String token;
    UUID item;
    String secret = "bK7#firstBackup$4";

    try (ConfigurableApplicationContext plain = start(database, state)) {
      token = register(plain);
      item = create(plain, token, secret);
    }
    KeyringFile original = KeyringFile.decode(Files.readAllBytes(keyringPath(state)));

    // The lock request writes a code bound to the target mode; the old settings still open the file.
    assertThatThrownBy(() -> start(database, state, "--keynest.keyring.unlock-change=request",
      "--keynest.keyring.new-unlock-file=" + first)).rootCause().isInstanceOf(KeyringOperations.CodeIssued.class);
    String lock = code(state);
    codesSeen.add(lock);
    assertThatThrownBy(() -> start(database, state, "--keynest.keyring.unlock-change=" + lock,
      "--keynest.keyring.new-unlock-file=" + first)).rootCause().isInstanceOf(KeyringUnlockChange.Changed.class)
      .hasMessageContaining("set keynest.keyring.unlock=passphrase");
    byte[] locked = Files.readAllBytes(keyringPath(state));
    assertThat(Arrays.copyOf(locked, 8)).isEqualTo("KNKEYRNG".getBytes(StandardCharsets.US_ASCII));
    assertThat(KeyringBackupFile.mode(locked)).isEqualTo(KeyringBackupFile.MODE_UNLOCK);
    assertNoKeyBytes(locked, original);
    assertThat(codeFile(state)).doesNotExist();
    assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(keyringPath(state)))).isEqualTo("rw-------");

    // Without the setting, without a secret, with a wrong secret: fixed refusals that name settings only.
    assertThatThrownBy(() -> start(database, state)).rootCause().hasMessage(KeyringFileCodec.LOCKED_FILE);
    assertThatThrownBy(() -> start(database, state, "--keynest.keyring.unlock=passphrase")).rootCause()
      .hasMessage(KeyringUnlockSecret.NO_SECRET);
    assertThatThrownBy(
      () -> start(database, state, "--keynest.keyring.unlock=passphrase", "--keynest.keyring.unlock-file=" + second))
      .rootCause().hasMessage(KeyringBackupFile.UNLOCK_UNREADABLE);

    // The right secret opens it; a manual rotation in unlock mode writes the file still locked.
    try (ConfigurableApplicationContext unlocked = start(database, state, unlockedWith(first))) {
      assertReveals(unlocked, token, item, secret);
    }
    assertThatThrownBy(() -> start(database, state, unlockedWith(first, "--keynest.keyring.rotate=request")))
      .rootCause().isInstanceOf(KeyringOperations.CodeIssued.class);
    String rotate = codeFile(state, "rotate");
    String unbacked = codeFile(state, "rotate-unbacked");
    codesSeen.addAll(List.of(rotate, unbacked));
    try (ConfigurableApplicationContext rotated = start(database, state,
      unlockedWith(first, "--keynest.keyring.rotate=" + rotate, "--keynest.keyring.rotate-unbacked=" + unbacked))) {
      assertReveals(rotated, token, item, secret);
    }
    byte[] afterRotation = Files.readAllBytes(keyringPath(state));
    assertThat(KeyringBackupFile.mode(afterRotation)).isEqualTo(KeyringBackupFile.MODE_UNLOCK);
    assertThat(Arrays.copyOfRange(afterRotation, 22, 38)).isEqualTo(Arrays.copyOfRange(locked, 22, 38));

    // A new secret: new salt, new epoch; the old secret no longer opens the file, and old codes no longer match.
    assertThatThrownBy(() -> start(database, state,
      unlockedWith(first, "--keynest.keyring.unlock-change=request", "--keynest.keyring.new-unlock-file=" + second)))
      .rootCause().isInstanceOf(KeyringOperations.CodeIssued.class);
    String change = code(state);
    codesSeen.add(change);
    assertThatThrownBy(() -> start(database, state,
      unlockedWith(first, "--keynest.keyring.unlock-change=" + change, "--keynest.keyring.new-unlock-file=" + second)))
      .rootCause().isInstanceOf(KeyringUnlockChange.Changed.class);
    byte[] changed = Files.readAllBytes(keyringPath(state));
    assertThat(Arrays.copyOfRange(changed, 22, 38)).isNotEqualTo(Arrays.copyOfRange(locked, 22, 38));
    assertThatThrownBy(() -> start(database, state, unlockedWith(first))).rootCause()
      .hasMessage(KeyringBackupFile.UNLOCK_UNREADABLE);
    assertThatThrownBy(() -> start(database, state,
      unlockedWith(second, "--keynest.keyring.unlock-change=" + change, "--keynest.keyring.new-unlock-file=" + first)))
      .rootCause().hasMessageStartingWith("keynest.keyring.unlock-change refused: the code does not match");
    try (ConfigurableApplicationContext reopened = start(database, state, unlockedWith(second))) {
      assertReveals(reopened, token, item, secret);
    }

    // Back to the default mode: a code for the target none, then the plain file opens without a secret.
    assertThatThrownBy(() -> start(database, state, unlockedWith(second, "--keynest.keyring.unlock-change=request")))
      .rootCause().isInstanceOf(KeyringOperations.CodeIssued.class);
    String unlock = code(state);
    codesSeen.add(unlock);
    assertThatThrownBy(() -> start(database, state, unlockedWith(second, "--keynest.keyring.unlock-change=" + unlock)))
      .rootCause().isInstanceOf(KeyringUnlockChange.Changed.class)
      .hasMessageContaining("set keynest.keyring.unlock=none");
    KeyringFile plainAgain = KeyringFile.decode(Files.readAllBytes(keyringPath(state)));
    assertThat(plainAgain.epoch()).isNotEqualTo(original.epoch());
    assertThatThrownBy(() -> start(database, state, unlockedWith(second))).rootCause()
      .hasMessage(KeyringFileCodec.PLAIN_FILE);
    try (ConfigurableApplicationContext plain = start(database, state)) {
      assertReveals(plain, token, item, secret);
    }

    for (String code : codesSeen)
      assertThat(output).doesNotContain(code).doesNotContain(code.toLowerCase());
    assertThat(output).doesNotContain(FIRST_SECRET).doesNotContain(SECOND_SECRET).doesNotContain(secret);
  }

  @Test
  void aNewInstallationStartsLockedWhenUnlockIsSet() throws Exception {
    Path state = ownerOnlyDirectory("state");
    Path first = secretFile("first-secret", FIRST_SECRET);
    String database = "keyring-unlock-new-" + UUID.randomUUID();
    try (ConfigurableApplicationContext context = start(database, state, unlockedWith(first))) {
      String token = register(context);
      UUID item = create(context, token, "bK7#secondBackup$4");
      assertReveals(context, token, item, "bK7#secondBackup$4");
    }
    assertThat(KeyringBackupFile.mode(Files.readAllBytes(keyringPath(state)))).isEqualTo(KeyringBackupFile.MODE_UNLOCK);
    // A start in the default mode refuses, and the setting that does not apply is refused by name.
    assertThatThrownBy(() -> start(database, state)).rootCause().hasMessage(KeyringFileCodec.LOCKED_FILE);
    assertThatThrownBy(() -> start(database, state, "--keynest.keyring.unlock-file=" + first)).rootCause()
      .hasMessageStartingWith("KEYNEST_KEYRING_UNLOCK_FILE (keynest.keyring.unlock-file) requires");
  }

  private static String[] unlockedWith(Path secret, String... extra) {
    List<String> args = new ArrayList<>(
      List.of("--keynest.keyring.unlock=passphrase", "--keynest.keyring.unlock-file=" + secret));
    args.addAll(List.of(extra));
    return args.toArray(String[]::new);
  }

  private static void assertNoKeyBytes(byte[] file, KeyringFile keyring) {
    for (MasterKey key : keyring.keys()) {
      if (!key.hasKeyBytes())
        continue;
      byte[] bytes = key.keyCopy();
      try {
        assertThat(indexOf(file, bytes)).isEqualTo(-1);
      } finally {
        Arrays.fill(bytes, (byte) 0);
      }
    }
  }

  private static int indexOf(byte[] haystack, byte[] needle) {
    outer : for (int i = 0; i + needle.length <= haystack.length; i++) {
      for (int j = 0; j < needle.length; j++)
        if (haystack[i + j] != needle[j])
          continue outer;
      return i;
    }
    return -1;
  }

  private static Path keyringPath(Path state) throws IOException {
    return state.toRealPath().resolve("keyring/keyring.v1");
  }

  private static Path codeFile(Path state) throws IOException {
    return state.toRealPath().resolve("keyring/codes/unlock-change.code");
  }

  private static String code(Path state) throws IOException {
    return read(codeFile(state));
  }

  private static String codeFile(Path state, String action) throws IOException {
    return read(state.toRealPath().resolve("keyring/codes/" + action + ".code"));
  }

  private static String read(Path file) throws IOException {
    Matcher matcher = CODE_LINE.matcher(Files.readString(file));
    assertThat(matcher.find()).isTrue();
    return matcher.group(1);
  }

  private static String register(ConfigurableApplicationContext context) {
    return context.getBean(TestAccounts.class).register("unlock-" + UUID.randomUUID() + "@example.invalid", ACCOUNT)
      .token();
  }

  private static UUID create(ConfigurableApplicationContext context, String token, String secret) {
    UserAccount owner = context.getBean(AuthService.class).requireUser("Bearer " + token);
    return context.getBean(VaultService.class)
      .create(owner, new VaultService.CreateVaultItemRequest("locked item", null, null, secret, false, null, null, 14))
      .id();
  }

  private static void assertReveals(ConfigurableApplicationContext context, String token, UUID item, String secret) {
    UserAccount owner = context.getBean(AuthService.class).requireUser("Bearer " + token);
    assertThat(context.getBean(VaultService.class).reveal(owner, item).password()).isEqualTo(secret);
  }

  private static ConfigurableApplicationContext start(String database, Path state, String... extra) {
    List<String> args = new ArrayList<>(
      List.of("--spring.datasource.url=jdbc:h2:mem:" + database + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "--keynest.vault.key-hex=", "--keynest.vault.key-id=vault-keyring-unlock",
        "--keynest.vault.allow-demo-key=false", "--keynest.rate-limit.enabled=false", "--spring.main.banner-mode=off",
        "--keynest.state-dir=" + state, "--keynest.keyring.enabled=true"));
    args.addAll(List.of(extra));
    return new SpringApplicationBuilder(ManagerApiApplication.class).web(WebApplicationType.NONE)
      .run(args.toArray(String[]::new));
  }

  private Path secretFile(String name, String content) throws IOException {
    Path path = temp.resolve(name);
    Files.writeString(path, content);
    return path;
  }

  private Path ownerOnlyDirectory(String name) throws IOException {
    Path path = Files.createDirectory(temp.resolve(name));
    Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwx------"));
    return path;
  }
}
