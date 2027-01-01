package dev.keynest.manager.keyring;

import dev.keynest.manager.ManagerApiApplication;
import dev.keynest.manager.auth.AuthService;
import dev.keynest.manager.auth.UserAccountRepository;
import dev.keynest.manager.run.RunSecrets;
import dev.keynest.manager.run.RunTokenFailure;
import dev.keynest.manager.runtoken.RunTokenTestAccess;
import dev.keynest.manager.runtoken.RunTokens;
import dev.keynest.manager.testing.TestAccounts;
import dev.keynest.manager.vault.VaultDataKeyReseal;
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
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR-0043 §3 and §5 with real starts, on H2 and PostgreSQL: what a run token covers follows its owner's data keys through
 * a rotation, every token goes with the compromise procedure, and none works under a key it was not made with.
 */
@ExtendWith(OutputCaptureExtension.class)
abstract class KeyringRunTokenContract {
  private static final Pattern CODE_LINE = Pattern.compile("(?m)^code=([A-Z2-7]{16})$");

  @TempDir
  Path temp;

  @Test
  void aRotationMovesTokensAndKeepsTheOldDataKeyWhileOneStillNamesIt(CapturedOutput output) throws Exception {
    Path state = ownerOnlyDirectory("state");
    String database = "run-token-rotation-" + UUID.randomUUID();
    UUID owner;
    UUID damagedOwner;
    String before;
    String token;
    String damagedToken;
    try (var first = start(database, state)) {
      // Neither owner has a Vault item, so only the tokens hold on to the data keys.
      owner = register(first);
      damagedOwner = register(first);
      token = RunTokenTestAccess.issue(first, owner, "Website deploy").token();
      damagedToken = RunTokenTestAccess.issue(first, damagedOwner, "Damaged").token();
      before = dataKey(first, owner, "active");
      assertThat(first.getBean(RunTokens.class).dataKeyIdsOf(owner)).containsExactly(before);
    }
    assertThatThrownBy(() -> start(database, state, "--keynest.keyring.rotate-data-keys=request")).rootCause()
      .isInstanceOf(KeyringOperations.CodeIssued.class);
    try (
      var rotated = start(database, state, "--keynest.keyring.rotate-data-keys=" + code(state, "rotate-data-keys"))) {
      JdbcTemplate jdbc = rotated.getBean(JdbcTemplate.class);
      assertThat(dataKey(rotated, owner, "retiring")).isEqualTo(before);

      // One owner's envelope is damaged; the other owner's wrapped data key can't be opened for now.
      byte[] damaged = jdbc.queryForObject("SELECT sealed_details FROM run_tokens WHERE owner_id = ?", byte[].class,
        damagedOwner);
      damaged[damaged.length - 1] ^= 1;
      jdbc.update("UPDATE run_tokens SET sealed_details = ? WHERE owner_id = ?", damaged, damagedOwner);
      byte[] wrapped = jdbc.queryForObject("SELECT wrapped_key FROM user_data_keys WHERE data_key_id = ?", byte[].class,
        before);
      byte[] unreadable = wrapped.clone();
      unreadable[unreadable.length - 1] ^= 1;
      jdbc.update("UPDATE user_data_keys SET wrapped_key = ? WHERE data_key_id = ?", unreadable, before);
      var reseal = rotated.getBean(VaultDataKeyReseal.class);
      for (int pass = 0; pass < 3; pass++)
        pass(reseal);
      assertThat(tokens(jdbc, damagedOwner)).as("nothing can open it any more").isZero();
      assertThat(RunTokenTestAccess.used(rotated, damagedToken)).isEmpty();
      assertThat(tokens(jdbc, owner)).as("the keyring may be repaired").isEqualTo(1);
      assertThat(dataKey(rotated, owner, "retiring")).as("still named by the token").isEqualTo(before);
      // Refused as unavailable, not as unknown, and listed without its details meanwhile.
      assertThatThrownBy(() -> RunTokenTestAccess.used(rotated, token)).isInstanceOf(RunTokens.Unavailable.class);
      assertThat(rotated.getBean(RunTokens.class).list(owner)).singleElement()
        .satisfies(listed -> assertThat(listed.details()).isNull());
      assertThat(RunTokenTestAccess.removeUnusable(rotated.getBean(RunTokens.class))).isZero();

      jdbc.update("UPDATE user_data_keys SET wrapped_key = ? WHERE data_key_id = ?", wrapped, before);
      assertThat(RunTokenTestAccess.used(rotated, token)).as("before its reseal").contains("Website deploy");
      for (int pass = 0; pass < 3; pass++)
        pass(reseal);
      String after = dataKey(rotated, owner, "active");
      assertThat(after).isNotEqualTo(before);
      assertThat(rotated.getBean(RunTokens.class).dataKeyIdsOf(owner)).containsExactly(after);
      assertThat(RunTokenTestAccess.used(rotated, token)).as("the same token").contains("Website deploy");
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM user_data_keys WHERE state = 'retiring' AND user_id = ?",
        Long.class, owner)).isZero();
    }
    assertThat(output).contains("1 run tokens were damaged and are deleted").doesNotContain(token)
      .doesNotContain("Website deploy");
  }

  /** ADR-0043 §4: when the keyring can't answer for an item, trying later can help, so the item isn't blamed. */
  @Test
  void anItemWhoseDataKeyCannotBeOpenedNowIsUnavailableAndNotNamed() throws Exception {
    Path state = ownerOnlyDirectory("state");
    String database = "run-token-item-key-" + UUID.randomUUID();
    String on = "--keynest.run-tokens.enabled=true";
    UUID owner;
    UUID item;
    try (var first = start(database, state, on)) {
      owner = register(first);
      var account = first.getBean(UserAccountRepository.class).findById(owner).orElseThrow();
      item = first.getBean(VaultService.class)
        .create(account,
          new VaultService.CreateVaultItemRequest("Deploy", null, null, "aB2#cD3$eF4%gH5&jK6*", false, null, null, 14))
        .id();
    }
    assertThatThrownBy(() -> start(database, state, on, "--keynest.keyring.rotate-data-keys=request")).rootCause()
      .isInstanceOf(KeyringOperations.CodeIssued.class);
    try (var rotated = start(database, state, on,
      "--keynest.keyring.rotate-data-keys=" + code(state, "rotate-data-keys"))) {
      JdbcTemplate jdbc = rotated.getBean(JdbcTemplate.class);
      String old = dataKey(rotated, owner, "retiring");
      // The token is sealed under the new data key, the item still under the old one.
      String token = RunTokenTestAccess.issue(rotated, owner, "Website deploy", "SECRET", item).token();
      byte[] digest = RunTokens.digestOf(token).orElseThrow();
      byte[] wrapped = jdbc.queryForObject("SELECT wrapped_key FROM user_data_keys WHERE data_key_id = ?", byte[].class,
        old);
      byte[] unreadable = wrapped.clone();
      unreadable[unreadable.length - 1] ^= 1;
      jdbc.update("UPDATE user_data_keys SET wrapped_key = ? WHERE data_key_id = ?", unreadable, old);
      RunSecrets secrets = rotated.getBean(RunSecrets.class);
      assertThatThrownBy(() -> secrets.release(digest)).isInstanceOfSatisfying(RunTokenFailure.class, failure -> {
        assertThat(failure.code()).isEqualTo(RunTokenFailure.Code.RUN_UNAVAILABLE);
        assertThat(failure.affected()).isEmpty();
      });
      jdbc.update("UPDATE user_data_keys SET wrapped_key = ? WHERE data_key_id = ?", wrapped, old);
      assertThat(secrets.release(digest).orElseThrow().secrets()).singleElement()
        .satisfies(secret -> assertThat(secret.value()).isEqualTo("aB2#cD3$eF4%gH5&jK6*"));
    }
  }

  @Test
  void theCompromiseProcedureDeletesEveryTokenAndTellsTheOperator(CapturedOutput output) throws Exception {
    Path state = ownerOnlyDirectory("state");
    String database = "run-token-compromise-" + UUID.randomUUID();
    String token;
    try (var first = start(database, state)) {
      token = RunTokenTestAccess.issue(first, register(first), "One").token();
      RunTokenTestAccess.issue(first, register(first), "Two");
    }
    assertThatThrownBy(() -> start(database, state, "--keynest.keyring.compromise=request")).rootCause()
      .isInstanceOf(KeyringOperations.CodeIssued.class);
    try (var unchanged = start(database, state)) {
      assertThat(count(unchanged)).as("a request changes nothing").isEqualTo(2);
    }
    try (var replaced = start(database, state, "--keynest.keyring.compromise=" + code(state, "compromise"))) {
      assertThat(count(replaced)).isZero();
      assertThat(RunTokenTestAccess.used(replaced, token)).isEmpty();
    }
    assertThat(output).contains("Compromise procedure: 2 run tokens deleted").doesNotContain(token);
  }

  @Test
  void aTokenMadeWithTheKeyringOffNeverWorksOnceItIsOnAndTheCleanupDeletesIt() throws Exception {
    Path state = ownerOnlyDirectory("state");
    String database = "run-token-keyring-later-" + UUID.randomUUID();
    String environmentKey = "--keynest.vault.key-hex=" + "5a".repeat(32);
    String token;
    try (var off = start(database, state, environmentKey, "--keynest.keyring.enabled=false")) {
      UUID owner = register(off);
      token = RunTokenTestAccess.issue(off, owner, "Before").token();
      assertThat(RunTokenTestAccess.used(off, token)).contains("Before");
      assertThat(off.getBean(RunTokens.class).dataKeyIdsOf(owner)).isEmpty();
      assertThat(RunTokenTestAccess.removeUnusable(off.getBean(RunTokens.class))).isZero();
    }
    try (var on = start(database, state, environmentKey)) {
      assertThat(RunTokenTestAccess.used(on, token)).isEmpty();
      assertThat(RunTokenTestAccess.removeUnusable(on.getBean(RunTokens.class))).isEqualTo(1);
      assertThat(count(on)).isZero();
    }
  }

  private static void pass(VaultDataKeyReseal reseal) {
    for (int batches = 0; batches < 100; batches++)
      if (reseal.runBatch().passComplete())
        return;
    throw new AssertionError("a reseal pass must end");
  }

  private static long count(ConfigurableApplicationContext context) {
    return context.getBean(JdbcTemplate.class).queryForObject("SELECT COUNT(*) FROM run_tokens", Long.class);
  }

  private static long tokens(JdbcTemplate jdbc, UUID owner) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM run_tokens WHERE owner_id = ?", Long.class, owner);
  }

  private static String dataKey(ConfigurableApplicationContext context, UUID owner, String state) {
    return context.getBean(JdbcTemplate.class).queryForObject(
      "SELECT data_key_id FROM user_data_keys WHERE user_id = ? AND state = ?", String.class, owner, state);
  }

  private static UUID register(ConfigurableApplicationContext context) {
    String token = context.getBean(TestAccounts.class)
      .register(UUID.randomUUID() + "@example.invalid", "Synthetic master passphrase!42").token();
    return context.getBean(AuthService.class).requireUser("Bearer " + token).getId();
  }

  private static String code(Path state, String action) throws IOException {
    var matcher = CODE_LINE.matcher(Files.readString(state.toRealPath().resolve("keyring/codes/" + action + ".code")));
    assertThat(matcher.find()).isTrue();
    return matcher.group(1);
  }

  /** The settings that point every start of one test at the same new, empty database. */
  abstract List<String> database(String name);

  private ConfigurableApplicationContext start(String database, Path state, String... extra) {
    List<String> args = new ArrayList<>(database(database));
    args.addAll(List.of("--keynest.rate-limit.enabled=false", "--spring.main.banner-mode=off",
      "--keynest.state-dir=" + state, "--keynest.keyring.reseal.interval-millis=3600000"));
    args.addAll(List.of(extra));
    if (!args.contains("--keynest.vault.allow-demo-key=true"))
      args.add("--keynest.vault.allow-demo-key=false");
    if (args.stream().noneMatch(arg -> arg.startsWith("--keynest.vault.key-hex=")))
      args.add("--keynest.vault.key-hex=");
    return new SpringApplicationBuilder(ManagerApiApplication.class).web(WebApplicationType.NONE)
      .run(args.toArray(String[]::new));
  }

  private Path ownerOnlyDirectory(String name) throws IOException {
    Path path = Files.createDirectory(temp.resolve(name));
    Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwx------"));
    return path;
  }
}
