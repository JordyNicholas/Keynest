package dev.keynest.manager.keyring;

import dev.keynest.manager.ManagerApiApplication;
import dev.keynest.manager.auth.AuthService;
import dev.keynest.manager.auth.UserAccount;
import dev.keynest.manager.testing.TestAccounts;
import dev.keynest.manager.vault.VaultDataKeyReseal;
import dev.keynest.manager.vault.VaultItemRepository;
import dev.keynest.manager.vault.VaultService;
import dev.keynest.seal.SealV2Envelope;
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
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.HexFormat;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR-0026 §3, the compromise procedure with real starts: the code replaces every master key in use and every data key,
 * the old master keys lose their bytes at once, the items stay readable and move to new data keys, and neither the code
 * nor any key reaches the log.
 */
@ExtendWith(OutputCaptureExtension.class)
class KeyringCompromiseIntegrationTest {

  private static final String ACCOUNT = "Synthetic master passphrase!42";
  private static final Pattern CODE_LINE = Pattern.compile("(?m)^code=([A-Z2-7]{16})$");

  @TempDir
  Path temp;

  @Test
  void theCompromiseProcedureReplacesEveryKeyAndRemovesTheOldMasterKeysAtOnce(CapturedOutput output) throws Exception {
    Path state = ownerOnlyDirectory("state");
    String database = "keyring-compromise-" + UUID.randomUUID();
    Map<UUID, String> secrets = new LinkedHashMap<>();
    List<String> tokens = new ArrayList<>();
    Map<UUID, String> before;

    try (ConfigurableApplicationContext first = start(database, state)) {
      for (String name : List.of("first", "second")) {
        String token = register(first, name);
        tokens.add(token);
        for (int i = 0; i < 2; i++) {
          String secret = "cP7#" + name + "Leaked" + (char) ('A' + i) + "$3";
          secrets.put(create(first, token, name + " item " + i, secret), secret);
        }
      }
      before = activeKeys(first);
      assertThat(before).hasSize(2);
    }
    KeyringFile original = keyring(state);
    List<String> oldIds = List.of(original.active().id(), original.pending().id());
    List<String> oldBytes = original.keys().stream().filter(MasterKey::hasKeyBytes)
      .filter(key -> oldIds.contains(key.id())).map(key -> HexFormat.of().formatHex(key.keyCopy())).toList();
    original.destroy();

    // A request writes the code to an owner-only file and stops; nothing changes and the code is not logged.
    assertThatThrownBy(() -> start(database, state, "--keynest.keyring.compromise=request")).rootCause()
      .isInstanceOf(KeyringOperations.CodeIssued.class).hasMessageContaining(codeFile(state, "compromise").toString());
    String code = code(state, "compromise");
    assertThat(mode(codeFile(state, "compromise"))).isEqualTo("rw-------");
    assertThat(keyring(state).counter()).isZero();
    assertThatThrownBy(() -> start(database, state, "--keynest.keyring.compromise=ABCDEFGHIJKLMNOP")).rootCause()
      .hasMessageStartingWith("keynest.keyring.compromise refused: the code does not match");

    try (ConfigurableApplicationContext replaced = start(database, state, "--keynest.keyring.compromise=" + code)) {
      KeyringFile keyring = keyring(state);
      assertThat(keyring.counter()).isEqualTo(1);
      assertThat(keyring.active().id()).isNotIn(oldIds);
      assertThat(keyring.pending().id()).isNotIn(oldIds);
      for (String id : oldIds)
        assertThat(keyring.keys()).filteredOn(key -> key.id().equals(id)).singleElement().satisfies(key -> {
          assertThat(key.state()).isEqualTo(MasterKeyState.RETIRED);
          assertThat(key.hasKeyBytes()).isFalse();
        });
      String file = HexFormat.of().formatHex(Files.readAllBytes(state.toRealPath().resolve("keyring/keyring.v1")));
      for (String bytes : oldBytes)
        assertThat(file).doesNotContain(bytes);

      // Every data key is retiring and wrapped under the new master key; the items still open.
      JdbcTemplate jdbc = replaced.getBean(JdbcTemplate.class);
      assertThat(jdbc.queryForList("SELECT data_key_id FROM user_data_keys WHERE state = 'retiring'", String.class))
        .containsExactlyInAnyOrderElementsOf(before.values());
      assertThat(jdbc.queryForList("SELECT DISTINCT master_key_id FROM user_data_keys", String.class))
        .containsExactly(keyring.active().id());
      assertRevealsAll(replaced, secrets, tokens);

      // The background reseal moves every item to a new data key and deletes the old ones.
      VaultDataKeyReseal reseal = replaced.getBean(VaultDataKeyReseal.class);
      for (int pass = 0; pass < 3; pass++)
        runResealPass(reseal);
      Map<UUID, String> after = activeKeys(replaced);
      assertThat(after).hasSize(2);
      assertThat(after.values()).doesNotContainAnyElementsOf(before.values());
      for (UUID user : after.keySet())
        assertThat(itemKeyIds(replaced, user)).containsOnly(after.get(user));
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM user_data_keys", Long.class)).isEqualTo(2);
      assertRevealsAll(replaced, secrets, tokens);
      keyring.destroy();
    }
    assertThat(codeFile(state, "compromise")).doesNotExist();

    // The next plain start opens the vault, and a code left set no longer matches.
    try (ConfigurableApplicationContext next = start(database, state)) {
      assertRevealsAll(next, secrets, tokens);
    }
    assertThatThrownBy(() -> start(database, state, "--keynest.keyring.compromise=" + code)).rootCause()
      .hasMessageStartingWith("keynest.keyring.compromise refused: the code does not match");

    assertThat(output).contains("Compromise procedure:").contains("2 compromised master keys retired");
    assertThat(output).doesNotContain(code).doesNotContain(code.toLowerCase());
    for (String bytes : oldBytes)
      assertThat(output).doesNotContainIgnoringCase(bytes);
    for (String secret : secrets.values())
      assertThat(output).doesNotContain(secret);
  }

  private static void runResealPass(VaultDataKeyReseal reseal) {
    for (int batches = 0; batches < 100; batches++)
      if (reseal.runBatch().passComplete())
        return;
    throw new AssertionError("a reseal pass must end");
  }

  private static Map<UUID, String> activeKeys(ConfigurableApplicationContext context) {
    Map<UUID, String> keys = new LinkedHashMap<>();
    context.getBean(JdbcTemplate.class)
      .query("SELECT user_id, data_key_id FROM user_data_keys WHERE state = 'active' ORDER BY user_id", rs -> {
        keys.put(rs.getObject(1, UUID.class), rs.getString(2));
      });
    return keys;
  }

  private static Set<String> itemKeyIds(ConfigurableApplicationContext context, UUID userId) {
    return context.getBean(VaultItemRepository.class).findAll().stream().filter(item -> item.getUserId().equals(userId))
      .map(item -> SealV2Envelope.fromBytes(item.getEnvelopeBytes()).keyId()).collect(Collectors.toSet());
  }

  private static KeyringFile keyring(Path state) throws IOException {
    return KeyringFile.decode(Files.readAllBytes(state.toRealPath().resolve("keyring/keyring.v1")));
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
      assertThat(vault.reveal(owner, entry.getKey()).password()).isEqualTo(entry.getValue());
    }
  }

  private static ConfigurableApplicationContext start(String database, Path state, String... extra) {
    List<String> args = new ArrayList<>(
      List.of("--spring.datasource.url=jdbc:h2:mem:" + database + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "--keynest.vault.key-hex=", "--keynest.vault.allow-demo-key=false", "--keynest.rate-limit.enabled=false",
        "--spring.main.banner-mode=off", "--keynest.state-dir=" + state, "--keynest.vault.seal-migration.batch-size=2",
        "--keynest.keyring.reseal.interval-millis=3600000"));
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
