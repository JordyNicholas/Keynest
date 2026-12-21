package dev.keynest.manager.keyring;

import dev.keynest.manager.ManagerApiApplication;
import dev.keynest.manager.auth.AuthService;
import dev.keynest.manager.auth.SessionTransport;
import dev.keynest.manager.auth.UserAccount;
import dev.keynest.manager.auth.secondfactor.SecondFactorKeys;
import dev.keynest.manager.auth.secondfactor.SecondFactorService;
import dev.keynest.manager.auth.secondfactor.TotpCodes;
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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR-0026 §3, data key rotation by code with real starts: the code binds its scope (every user or one user ID), the
 * rotation retires the active data keys in that scope, the background reseal moves each item to its owner's new key and
 * deletes a retiring key once no item names it, and no code reaches the log.
 */
@ExtendWith(OutputCaptureExtension.class)
class KeyringDataKeyRotationIntegrationTest {

  private static final String ACCOUNT = "Synthetic master passphrase!42";
  private static final Pattern CODE_LINE = Pattern.compile("(?m)^code=([A-Z2-7]{16})$");

  @TempDir
  Path temp;

  @Test
  void rotatingEveryUsersDataKeysByCodeResealsTheirItemsAndDeletesTheOldKeys(CapturedOutput output) throws Exception {
    Path state = ownerOnlyDirectory("state");
    String database = "data-key-rotation-" + UUID.randomUUID();
    Map<UUID, String> secrets = new LinkedHashMap<>();
    List<String> tokens = new ArrayList<>();
    List<String> codesSeen = new ArrayList<>();
    Map<UUID, String> before;

    try (ConfigurableApplicationContext first = start(database, state)) {
      for (String name : List.of("first", "second")) {
        String token = register(first, name);
        tokens.add(token);
        for (int i = 0; i < 3; i++) {
          String secret = "dK4#" + name + "Rotation" + (char) ('A' + i) + "$9";
          secrets.put(create(first, token, name + " item " + i, secret), secret);
        }
      }
      before = activeKeys(first);
      assertThat(before).hasSize(2);
    }

    // A request start writes the code, bound to the scope, and stops; nothing changes and no code is logged.
    assertThatThrownBy(() -> start(database, state, "--keynest.keyring.rotate-data-keys=request")).rootCause()
      .isInstanceOf(KeyringOperations.CodeIssued.class)
      .hasMessageContaining(codeFile(state, "rotate-data-keys").toString()).hasMessageContaining("scope=all");
    String code = code(state, "rotate-data-keys");
    codesSeen.add(code);
    assertThat(Files.readString(codeFile(state, "rotate-data-keys"))).contains("scope=all");
    assertThat(mode(codeFile(state, "rotate-data-keys"))).isEqualTo("rw-------");
    assertThat(keyring(state).counter()).isZero();

    // The code works only for the scope it was issued for, and a wrong code is refused.
    UUID someone = before.keySet().iterator().next();
    assertThatThrownBy(
      () -> start(database, state, "--keynest.keyring.rotate-data-keys=" + code, "--keynest.keyring.scope=" + someone))
      .rootCause().hasMessageStartingWith("keynest.keyring.rotate-data-keys refused: the code does not match");
    assertThatThrownBy(() -> start(database, state, "--keynest.keyring.rotate-data-keys=ABCDEFGHIJKLMNOP")).rootCause()
      .hasMessageStartingWith("keynest.keyring.rotate-data-keys refused: the code does not match");

    try (ConfigurableApplicationContext rotated = start(database, state,
      "--keynest.keyring.rotate-data-keys=" + code.toLowerCase(), "--keynest.keyring.scope=ALL")) {
      JdbcTemplate jdbc = rotated.getBean(JdbcTemplate.class);
      assertThat(jdbc.queryForList("SELECT data_key_id FROM user_data_keys WHERE state = 'retiring'", String.class))
        .containsExactlyInAnyOrderElementsOf(before.values());
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM user_data_keys WHERE state = 'active'", Long.class))
        .isZero();
      // Items still reveal with their retiring keys before the reseal moves them.
      assertRevealsAll(rotated, secrets, tokens);

      VaultDataKeyReseal reseal = rotated.getBean(VaultDataKeyReseal.class);
      runResealPass(reseal);

      Map<UUID, String> after = activeKeys(rotated);
      assertThat(after).hasSize(2);
      assertThat(after.values()).doesNotContainAnyElementsOf(before.values());
      for (UUID user : after.keySet())
        assertThat(itemKeyIds(rotated, user)).containsOnly(after.get(user));
      // The first pass that finds an old key unused keeps it, so a read that loaded an item just before it moved
      // still opens; the next pass deletes it.
      assertThat(jdbc.queryForList("SELECT data_key_id FROM user_data_keys WHERE state = 'retiring'", String.class))
        .containsExactlyInAnyOrderElementsOf(before.values());
      runResealPass(reseal);
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM user_data_keys", Long.class)).isEqualTo(2);
      assertThat(output).doesNotContain("no retiring data key is left");
      runResealPass(reseal);
      assertRevealsAll(rotated, secrets, tokens);
    }
    assertThat(keyring(state).counter()).isEqualTo(1);
    assertThat(codeFile(state, "rotate-data-keys")).doesNotExist();
    assertThat(output).contains("Data keys rotated for every user: 2 active data keys are retiring.")
      .contains("Data key reseal pass: 6 items moved to their owners' active data keys, 0 retiring data keys deleted.")
      .contains("Data key reseal pass: 0 items moved to their owners' active data keys, 2 retiring data keys deleted.")
      .contains("Data key reseal: no retiring data key is left; every item uses its owner's active data key.");

    // A code left set no longer matches.
    assertThatThrownBy(() -> start(database, state, "--keynest.keyring.rotate-data-keys=" + code)).rootCause()
      .hasMessageStartingWith("keynest.keyring.rotate-data-keys refused: the code does not match");

    for (String seen : codesSeen)
      assertThat(output).doesNotContain(seen).doesNotContain(seen.toLowerCase());
    for (String secret : secrets.values())
      assertThat(output).doesNotContain(secret);
  }

  @Test
  void oneUsersRotationLeavesOtherUsersKeysAndAFailingItemKeepsItsKeyUntilItMoves(CapturedOutput output)
    throws Exception {
    Path state = ownerOnlyDirectory("state");
    String database = "data-key-rotation-one-" + UUID.randomUUID();
    Map<UUID, String> secrets = new LinkedHashMap<>();
    List<String> tokens = new ArrayList<>();
    UUID target;
    UUID broken;
    Map<UUID, String> before;

    try (ConfigurableApplicationContext first = start(database, state)) {
      for (String name : List.of("target", "bystander")) {
        String token = register(first, name);
        tokens.add(token);
        for (int i = 0; i < 2; i++) {
          String secret = "oN3#" + (name.equals("target") ? "Aimed" : "Nearby") + "Just" + (char) ('A' + i) + "$7";
          secrets.put(create(first, token, name + " item " + i, secret), secret);
        }
      }
      target = owner(first, tokens.getFirst()).getId();
      before = activeKeys(first);
      broken = secrets.keySet().iterator().next();
    }

    assertThatThrownBy(() -> start(database, state, "--keynest.keyring.rotate-data-keys=request",
      "--keynest.keyring.scope=" + target.toString().toUpperCase())).rootCause()
      .isInstanceOf(KeyringOperations.CodeIssued.class);
    assertThat(Files.readString(codeFile(state, "rotate-data-keys"))).contains("scope=" + target);
    String code = code(state, "rotate-data-keys");

    try (ConfigurableApplicationContext rotated = start(database, state, "--keynest.keyring.rotate-data-keys=" + code,
      "--keynest.keyring.scope=" + target)) {
      JdbcTemplate jdbc = rotated.getBean(JdbcTemplate.class);
      assertThat(jdbc.queryForList("SELECT data_key_id FROM user_data_keys WHERE state = 'retiring'", String.class))
        .containsExactly(before.get(target));

      // One of the target's items no longer opens: its reseal fails, and its retiring key stays.
      byte[] envelope = jdbc.queryForObject("SELECT envelope_bytes FROM vault_items WHERE id = ?", byte[].class,
        broken);
      byte[] damaged = envelope.clone();
      damaged[damaged.length - 1] ^= 1;
      jdbc.update("UPDATE vault_items SET envelope_bytes = ? WHERE id = ?", damaged, broken);
      runResealPass(rotated.getBean(VaultDataKeyReseal.class));
      assertThat(
        jdbc.queryForObject("SELECT state FROM user_data_keys WHERE data_key_id = ?", String.class, before.get(target)))
        .isEqualTo("retiring");
      assertThat(output).contains("1 items or keys could not be moved yet");

      // Once it opens again, the next pass moves it and deletes the key.
      jdbc.update("UPDATE vault_items SET envelope_bytes = ? WHERE id = ?", envelope, broken);
      runResealPass(rotated.getBean(VaultDataKeyReseal.class));
      runResealPass(rotated.getBean(VaultDataKeyReseal.class));
      Map<UUID, String> after = activeKeys(rotated);
      assertThat(after.get(target)).isNotEqualTo(before.get(target));
      assertThat(itemKeyIds(rotated, target)).containsOnly(after.get(target));
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM user_data_keys WHERE data_key_id = ?", Long.class,
        before.get(target))).isZero();
      // The other user's key is untouched.
      UUID bystander = before.keySet().stream().filter(user -> !user.equals(target)).findFirst().orElseThrow();
      assertThat(after.get(bystander)).isEqualTo(before.get(bystander));
      assertThat(itemKeyIds(rotated, bystander)).containsOnly(before.get(bystander));
      assertRevealsAll(rotated, secrets, tokens);
    }
    assertThat(output).doesNotContain(code);
  }

  @Test
  void aRotationRequestWithNoDataKeysIsRefused() throws Exception {
    Path state = ownerOnlyDirectory("state");
    String database = "data-key-rotation-empty-" + UUID.randomUUID();
    try (ConfigurableApplicationContext empty = start(database, state)) {
      assertThat(empty.getBean(JdbcTemplate.class).queryForObject("SELECT COUNT(*) FROM user_data_keys", Long.class))
        .isZero();
    }
    assertThatThrownBy(() -> start(database, state, "--keynest.keyring.rotate-data-keys=request")).rootCause()
      .hasMessage("keynest.keyring.rotate-data-keys refused: no user has an active data key to rotate");
    String nobody = UUID.randomUUID().toString();
    assertThatThrownBy(
      () -> start(database, state, "--keynest.keyring.rotate-data-keys=request", "--keynest.keyring.scope=" + nobody))
      .rootCause()
      .hasMessage("keynest.keyring.rotate-data-keys refused: user " + nobody + " has no active data key to rotate");
    assertThat(codeFile(state, "rotate-data-keys")).doesNotExist();
  }

  @Test
  void aSecondFactorSecretMovesToTheNewDataKeyAndKeepsWorking() throws Exception {
    Path state = ownerOnlyDirectory("state");
    String database = "data-key-rotation-second-factor-" + UUID.randomUUID();
    String secret;
    UUID ownerId;
    try (ConfigurableApplicationContext first = start(database, state)) {
      String token = register(first, "second-factor");
      ownerId = owner(first, token).getId();
      create(first, token, "an item", "dK4#secondFactorRotationA$9");
      SecondFactorService secondFactors = first.getBean(SecondFactorService.class);
      secret = secondFactors.setup(ownerId, () -> {
      }).secret();
      secondFactors.confirm(ownerId, TotpCodes.at(secret, Instant.now()), "no session kept", () -> {
      });
      // The secret is sealed under the owner's data key, and the inventory counts it there.
      assertThat(first.getBean(SecondFactorKeys.class).dataKeyIdOf(ownerId)).contains(activeKeys(first).get(ownerId));
    }

    assertThatThrownBy(
      () -> start(database, state, "--keynest.keyring.rotate-data-keys=request", "--keynest.keyring.scope=" + ownerId))
      .rootCause().hasMessageContaining("rotate-data-keys");
    String code = code(state, "rotate-data-keys");
    try (ConfigurableApplicationContext rotated = start(database, state, "--keynest.keyring.rotate-data-keys=" + code,
      "--keynest.keyring.scope=" + ownerId)) {
      String retiring = rotated.getBean(SecondFactorKeys.class).dataKeyIdOf(ownerId).orElseThrow();
      runResealPass(rotated.getBean(VaultDataKeyReseal.class));
      String active = activeKeys(rotated).get(ownerId);
      assertThat(active).isNotEqualTo(retiring);
      assertThat(rotated.getBean(SecondFactorKeys.class).dataKeyIdOf(ownerId)).contains(active);
      runResealPass(rotated.getBean(VaultDataKeyReseal.class));
      // The retiring key is gone once neither an item nor the second-factor secret names it.
      assertThat(rotated.getBean(JdbcTemplate.class).queryForObject(
        "SELECT COUNT(*) FROM user_data_keys WHERE user_id = ? AND data_key_id = ?", Integer.class, ownerId, retiring))
        .isZero();
      // The resealed secret still checks the owner's codes.
      SecondFactorService secondFactors = rotated.getBean(SecondFactorService.class);
      // Turning the second factor on signed out the registration session, so read the account directly.
      UserAccount account = rotated.getBean(dev.keynest.manager.auth.UserAccountRepository.class).findById(ownerId)
        .orElseThrow();
      String hash = account.getPasswordHash();
      var verdict = new TransactionTemplate(rotated.getBean(PlatformTransactionManager.class)).execute(status -> {
        var challenge = secondFactors.issueChallenge(ownerId, SessionTransport.BEARER, hash);
        return secondFactors.verifyChallenge(SecondFactorService.challengeDigest(challenge.challenge()).orElseThrow(),
          account, SessionTransport.BEARER,
          new SecondFactorService.Proof(TotpCodes.at(secret, Instant.now().plusSeconds(30)), null, null));
      });
      assertThat(verdict).isEqualTo(SecondFactorService.Verdict.ACCEPTED);
    }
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
