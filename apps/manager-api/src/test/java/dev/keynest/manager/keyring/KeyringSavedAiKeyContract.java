package dev.keynest.manager.keyring;

import dev.keynest.manager.ManagerApiApplication;
import dev.keynest.manager.ai.SavedAiKeyTestAccess;
import dev.keynest.manager.ai.SavedAiKeys;
import dev.keynest.manager.auth.AuthService;
import dev.keynest.manager.testing.TestAccounts;
import dev.keynest.manager.vault.VaultDataKeyReseal;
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
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR-0041 §3 with real starts, on H2 and PostgreSQL: a saved AI key follows its owner's data keys through a rotation,
 * is deleted by the compromise procedure, and never stays under a key it was not saved with.
 */
@ExtendWith(OutputCaptureExtension.class)
abstract class KeyringSavedAiKeyContract {
  private static final Pattern CODE_LINE = Pattern.compile("(?m)^code=([A-Z2-7]{16})$");
  private static final String GOOGLE = "synthetic-google-key-rotation";
  private static final String OPENAI = "synthetic-openai-key-rotation";

  @TempDir
  Path temp;

  @Test
  void aRotationMovesSavedKeysAndKeepsTheOldDataKeyWhileOneStillNamesIt(CapturedOutput output) throws Exception {
    Path state = ownerOnlyDirectory("state");
    String database = "saved-key-rotation-" + UUID.randomUUID();
    UUID owner;
    UUID damagedOwner;
    String before;
    try (var first = start(database, state)) {
      // Neither owner has a Vault item, so only the saved keys hold on to the data keys.
      owner = register(first);
      damagedOwner = register(first);
      SavedAiKeyTestAccess.store(first, owner, "gemini", GOOGLE, Instant.now());
      SavedAiKeyTestAccess.store(first, owner, "openai", OPENAI, Instant.now());
      SavedAiKeyTestAccess.store(first, damagedOwner, "gemini", GOOGLE, Instant.now());
      before = dataKey(first, owner, "active");
      assertThat(first.getBean(SavedAiKeys.class).dataKeyIdsOf(owner)).containsExactly(before);
    }
    assertThatThrownBy(() -> start(database, state, "--keynest.keyring.rotate-data-keys=request")).rootCause()
      .isInstanceOf(KeyringOperations.CodeIssued.class);
    try (
      var rotated = start(database, state, "--keynest.keyring.rotate-data-keys=" + code(state, "rotate-data-keys"))) {
      JdbcTemplate jdbc = rotated.getBean(JdbcTemplate.class);
      assertThat(dataKey(rotated, owner, "retiring")).isEqualTo(before);

      // One owner's envelope is damaged; the other owner's wrapped data key can't be opened for now.
      byte[] damaged = jdbc.queryForObject("SELECT sealed_key FROM account_ai_keys WHERE owner_id = ?", byte[].class,
        damagedOwner);
      damaged[damaged.length - 1] ^= 1;
      jdbc.update("UPDATE account_ai_keys SET sealed_key = ? WHERE owner_id = ?", damaged, damagedOwner);
      byte[] wrapped = jdbc.queryForObject("SELECT wrapped_key FROM user_data_keys WHERE data_key_id = ?", byte[].class,
        before);
      byte[] unreadable = wrapped.clone();
      unreadable[unreadable.length - 1] ^= 1;
      jdbc.update("UPDATE user_data_keys SET wrapped_key = ? WHERE data_key_id = ?", unreadable, before);
      var reseal = rotated.getBean(VaultDataKeyReseal.class);
      for (int pass = 0; pass < 3; pass++)
        pass(reseal);
      assertThat(saved(jdbc, damagedOwner)).as("nothing can open it any more").isZero();
      assertThat(saved(jdbc, owner)).as("the keyring may be repaired").isEqualTo(2);
      assertThat(dataKey(rotated, owner, "retiring")).as("still named by the saved keys").isEqualTo(before);

      jdbc.update("UPDATE user_data_keys SET wrapped_key = ? WHERE data_key_id = ?", wrapped, before);
      assertThat(SavedAiKeyTestAccess.opened(rotated, owner, "gemini")).as("before its reseal").isEqualTo(GOOGLE);
      for (int pass = 0; pass < 3; pass++)
        pass(reseal);
      String after = dataKey(rotated, owner, "active");
      assertThat(after).isNotEqualTo(before);
      assertThat(rotated.getBean(SavedAiKeys.class).dataKeyIdsOf(owner)).isEqualTo(Set.of(after));
      assertThat(SavedAiKeyTestAccess.opened(rotated, owner, "gemini")).isEqualTo(GOOGLE);
      assertThat(SavedAiKeyTestAccess.opened(rotated, owner, "openai")).isEqualTo(OPENAI);
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM user_data_keys WHERE state = 'retiring' AND user_id = ?",
        Long.class, owner)).isZero();
    }
    assertThat(output).contains("1 saved AI provider keys were damaged and are deleted").doesNotContain(GOOGLE)
      .doesNotContain(OPENAI);
  }

  @Test
  void theCompromiseProcedureDeletesEverySavedKeyAndTellsTheOperator(CapturedOutput output) throws Exception {
    Path state = ownerOnlyDirectory("state");
    String database = "saved-key-compromise-" + UUID.randomUUID();
    try (var first = start(database, state)) {
      SavedAiKeyTestAccess.store(first, register(first), "gemini", GOOGLE, Instant.now());
      SavedAiKeyTestAccess.store(first, register(first), "openai", OPENAI, Instant.now());
    }
    assertThatThrownBy(() -> start(database, state, "--keynest.keyring.compromise=request")).rootCause()
      .isInstanceOf(KeyringOperations.CodeIssued.class);
    try (var unchanged = start(database, state)) {
      assertThat(count(unchanged)).as("a request changes nothing").isEqualTo(2);
    }
    try (var replaced = start(database, state, "--keynest.keyring.compromise=" + code(state, "compromise"))) {
      assertThat(count(replaced)).isZero();
    }
    assertThat(output).contains("Compromise procedure: 2 saved AI provider keys deleted").doesNotContain(GOOGLE)
      .doesNotContain(OPENAI);
  }

  @Test
  void aKeySavedWithTheKeyringOffIsNeverUsedOnceItIsOnAndTheCleanupDeletesIt() throws Exception {
    Path state = ownerOnlyDirectory("state");
    String database = "saved-key-keyring-later-" + UUID.randomUUID();
    String environmentKey = "--keynest.vault.key-hex=" + "5a".repeat(32);
    UUID owner;
    try (var off = start(database, state, environmentKey, "--keynest.keyring.enabled=false")) {
      owner = register(off);
      enableSecondFactor(off, owner);
      SavedAiKeyTestAccess.store(off, owner, "gemini", GOOGLE, secondFactor(off, owner));
      assertThat(SavedAiKeyTestAccess.opened(off, owner, "gemini")).isEqualTo(GOOGLE);
      assertThat(off.getBean(VaultKeys.class).writesUnderDemoKey()).isFalse();
      assertThat(off.getBean(SavedAiKeys.class).dataKeyIdsOf(owner)).isEmpty();
      assertThat(SavedAiKeyTestAccess.removeUnusable(off.getBean(SavedAiKeys.class))).isZero();
    }
    try (var on = start(database, state, environmentKey)) {
      assertThatThrownBy(() -> SavedAiKeyTestAccess.opened(on, owner, "gemini"))
        .hasMessage("saved key refused: it names no data key");
      assertThat(SavedAiKeyTestAccess.removeUnusable(on.getBean(SavedAiKeys.class))).isEqualTo(1);
      assertThat(count(on)).isZero();
      // Until the keyring backup is confirmed no data key is written, so a save is refused (AI_KEY_CUSTODY_NOT_READY).
      assertThat(on.getBean(VaultKeys.class).dataKeyWrites()).isFalse();
    }
  }

  @Test
  void thePublicDemoKeyIsRecognizedAndADataKeyNeverCountsAsOne() throws Exception {
    Path state = ownerOnlyDirectory("state");
    String database = "saved-key-demo-" + UUID.randomUUID();
    String demo = "--keynest.vault.key-hex=" + dev.keynest.manager.config.VaultKeyProperties.DEMO_KEY_HEX;
    try (var off = start(database, state, demo, "--keynest.vault.allow-demo-key=true",
      "--keynest.keyring.enabled=false")) {
      assertThat(off.getBean(VaultKeys.class).writesUnderDemoKey()).isTrue();
    }
    try (var on = start("saved-key-no-demo-" + UUID.randomUUID(), ownerOnlyDirectory("other"))) {
      assertThat(on.getBean(VaultKeys.class).dataKeyWrites()).isTrue();
      assertThat(on.getBean(VaultKeys.class).writesUnderDemoKey()).isFalse();
    }
  }

  private static void pass(VaultDataKeyReseal reseal) {
    for (int batches = 0; batches < 100; batches++)
      if (reseal.runBatch().passComplete())
        return;
    throw new AssertionError("a reseal pass must end");
  }

  private static void enableSecondFactor(ConfigurableApplicationContext context, UUID owner) {
    context.getBean(JdbcTemplate.class).update(
      "INSERT INTO account_second_factor (owner_id, state, sealed_secret, "
        + "row_version, created_at, confirmed_at) VALUES (?, 'active', ?, 1, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)",
      owner, new byte[64]);
  }

  private static Instant secondFactor(ConfigurableApplicationContext context, UUID owner) {
    return context.getBean(JdbcTemplate.class)
      .queryForObject("SELECT confirmed_at FROM account_second_factor WHERE owner_id = ?",
        java.time.OffsetDateTime.class, owner)
      .toInstant();
  }

  private static long count(ConfigurableApplicationContext context) {
    return context.getBean(JdbcTemplate.class).queryForObject("SELECT COUNT(*) FROM account_ai_keys", Long.class);
  }

  private static long saved(JdbcTemplate jdbc, UUID owner) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM account_ai_keys WHERE owner_id = ?", Long.class, owner);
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
