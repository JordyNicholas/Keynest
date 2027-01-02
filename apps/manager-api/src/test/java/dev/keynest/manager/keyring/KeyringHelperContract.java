package dev.keynest.manager.keyring;

import dev.keynest.manager.ManagerApiApplication;
import dev.keynest.manager.auth.AuthService;
import dev.keynest.manager.helper.HelperEndings;
import dev.keynest.manager.helper.HelperTestAccess;
import dev.keynest.manager.helper.Helpers;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR-0047 §5 and §7 with real starts, on H2 and PostgreSQL: helpers and their tasks follow their owner's data keys
 * through a rotation, all of it goes with the compromise procedure, and nothing works under a key it was not made with.
 */
@ExtendWith(OutputCaptureExtension.class)
abstract class KeyringHelperContract {
  private static final Pattern CODE_LINE = Pattern.compile("(?m)^code=([A-Z2-7]{16})$");
  private static final String NAME = "Canary helper 51ce";
  private static final String TITLE = "Canary login 9b30";

  private static final List<String> ON = List.of("--keynest.browser-session.enabled=true",
    "--keynest.browser-session.origin=https://keynest.example", "--keynest.agent-tools.enabled=true",
    "--keynest.agent-runs.enabled=true", "--keynest.agent-runs.unreviewed=made-up-logins-only");

  @TempDir
  Path temp;

  @Test
  void aRotationMovesHelpersAndTasksAndTheOldDataKeyWaitsForTheSession(CapturedOutput output) throws Exception {
    Path state = ownerOnlyDirectory("state");
    String database = "helper-rotation-" + UUID.randomUUID();
    UUID owner;
    UUID damagedOwner;
    String before;
    String session;
    UUID login = UUID.randomUUID();
    try (var first = start(database, state)) {
      owner = register(first);
      damagedOwner = register(first);
      session = HelperTestAccess.started(first, owner, NAME);
      HelperTestAccess.allowed(first, owner, session, "deploy", login);
      HelperTestAccess.declined(first, owner, HelperTestAccess.asked(first, owner, "deploy", TITLE));
      HelperTestAccess.started(first, damagedOwner, NAME);
      before = dataKey(first, owner, "active");
      assertThat(named(first, owner)).containsExactly(before);
    }
    assertThatThrownBy(() -> start(database, state, "--keynest.keyring.rotate-data-keys=request")).rootCause()
      .isInstanceOf(KeyringOperations.CodeIssued.class);
    try (
      var rotated = start(database, state, "--keynest.keyring.rotate-data-keys=" + code(state, "rotate-data-keys"))) {
      JdbcTemplate jdbc = rotated.getBean(JdbcTemplate.class);
      byte[] damaged = jdbc.queryForObject("SELECT sealed_details FROM agent_helpers WHERE owner_id = ?", byte[].class,
        damagedOwner);
      damaged[damaged.length - 1] ^= 1;
      jdbc.update("UPDATE agent_helpers SET sealed_details = ? WHERE owner_id = ?", damaged, damagedOwner);
      assertThat(HelperTestAccess.used(rotated, session)).as("before its reseal").contains(Map.of("deploy", "ALLOWED"));
      var reseal = rotated.getBean(VaultDataKeyReseal.class);
      for (int pass = 0; pass < 3; pass++)
        pass(reseal);
      assertThat(rotated.getBean(Helpers.class).list(damagedOwner)).as("nothing can open it any more").isEmpty();
      assertThat(HelperTestAccess.used(rotated, session)).as("the same session").contains(Map.of("deploy", "ALLOWED"));
      assertThat(rotated.getBean(Helpers.class).list(owner)).singleElement()
        .satisfies(listed -> assertThat(listed.name()).isEqualTo(NAME));
      String after = dataKey(rotated, owner, "active");
      assertThat(after).isNotEqualTo(before);
      assertThat(HelperTestAccess.receipts(rotated, owner)).containsExactly("DECLINED " + TITLE);
      // The helper, its task and the receipt moved. The session didn't, and holds on to the old key until it ends.
      assertThat(named(rotated, owner)).containsExactlyInAnyOrder(before, after);
      assertThat(dataKey(rotated, owner, "retiring")).isEqualTo(before);
      HelperTestAccess.started(rotated, owner, "Another");
      jdbc.update("DELETE FROM agent_helper_sessions WHERE owner_id = ?", owner);
      jdbc.update("DELETE FROM agent_ask_permissions WHERE owner_id = ?", owner);
      for (int pass = 0; pass < 3; pass++)
        pass(reseal);
      assertThat(named(rotated, owner)).containsExactly(after);
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM user_data_keys WHERE state = 'retiring' AND user_id = ?",
        Long.class, owner)).isZero();
      assertThat(rotated.getBean(Helpers.class).list(owner)).extracting(Helpers.Listed::name)
        .containsExactlyInAnyOrder(NAME, "Another");
    }
    assertThat(output).contains("1 agent helpers, tasks or run receipts were damaged and are deleted")
      .doesNotContain(session, NAME, TITLE);
  }

  /** What can't be opened for now isn't known to be wrong, so it stays. */
  @Test
  void aDataKeyThatCannotBeOpenedNowRefusesTheSessionAndDeletesNothing() throws Exception {
    Path state = ownerOnlyDirectory("state");
    String database = "helper-key-" + UUID.randomUUID();
    UUID owner;
    String session;
    try (var first = start(database, state)) {
      owner = register(first);
      session = HelperTestAccess.started(first, owner, NAME);
      HelperTestAccess.allowed(first, owner, session, "deploy", UUID.randomUUID());
      HelperTestAccess.handedOver(first, owner, session, HelperTestAccess.asked(first, owner, "deploy", TITLE));
      HelperTestAccess.asked(first, owner, "deploy", "Another login");
    }
    try (var broken = start(database, state)) {
      broken.getBean(JdbcTemplate.class).update("UPDATE user_data_keys SET wrapped_key = ? WHERE user_id = ?",
        new byte[60], owner);
      assertThatThrownBy(() -> HelperTestAccess.used(broken, session)).isInstanceOf(RuntimeException.class)
        .hasMessageContaining("its key is not available").hasNoCause();
      HelperTestAccess.clean(broken);
      assertThat(broken.getBean(Helpers.class).list(owner)).singleElement()
        .satisfies(listed -> assertThat(listed.name()).isNull());
      assertThat(count(broken, "agent_tasks")).isEqualTo(1);
      assertThat(count(broken, "agent_runs")).isEqualTo(2);
      // A run's time ends it all the same, and not the other one.
      broken.getBean(JdbcTemplate.class).update("UPDATE agent_runs SET ends_at = asked_at WHERE state = 'ASKED'");
      HelperTestAccess.clean(broken);
      assertThat(count(broken, "agent_runs")).isEqualTo(1);
      // An ending never fails for it, such as a password change: the run goes, and its end is recorded.
      HelperTestAccess.endAll(broken, owner);
      assertThat(count(broken, "agent_runs")).isZero();
      assertThat(count(broken, "security_events WHERE action = 'AGENT_RUN_END' AND http_status = 0")).isEqualTo(1);
    }
  }

  /** ADR-0047 §7: with the switch off every open run ends at the start, and the receipts stay. */
  @Test
  void aStartWithAgentRunsOffEndsEveryOpenRun() throws Exception {
    Path state = ownerOnlyDirectory("state");
    String database = "helper-switch-" + UUID.randomUUID();
    UUID owner;
    try (var on = start(database, state)) {
      owner = register(on);
      String session = HelperTestAccess.started(on, owner, NAME);
      HelperTestAccess.allowed(on, owner, session, "deploy", UUID.randomUUID());
      HelperTestAccess.handedOver(on, owner, session, HelperTestAccess.asked(on, owner, "deploy", "One"));
      HelperTestAccess.asked(on, owner, "deploy", "Two");
    }
    try (var off = start(database, state, "--keynest.agent-runs.enabled=false")) {
      assertThat(HelperTestAccess.receipts(off, owner)).containsExactlyInAnyOrder("UNKNOWN One", "WITHDRAWN Two");
      assertThat(count(off, "agent_runs WHERE ended_at IS NULL")).isZero();
    }
  }

  @Test
  void theCompromiseProcedureDeletesAllOfItAndTellsTheOperator(CapturedOutput output) throws Exception {
    Path state = ownerOnlyDirectory("state");
    String database = "helper-compromise-" + UUID.randomUUID();
    String session;
    try (var first = start(database, state)) {
      UUID owner = register(first);
      session = HelperTestAccess.started(first, owner, NAME);
      HelperTestAccess.allowed(first, owner, session, "deploy", UUID.randomUUID());
      HelperTestAccess.asked(first, owner, "deploy", TITLE);
      HelperTestAccess.started(first, register(first), NAME);
    }
    assertThatThrownBy(() -> start(database, state, "--keynest.keyring.compromise=request")).rootCause()
      .isInstanceOf(KeyringOperations.CodeIssued.class);
    try (var unchanged = start(database, state)) {
      assertThat(count(unchanged, "agent_helpers")).as("a request changes nothing").isEqualTo(2);
    }
    try (var replaced = start(database, state, "--keynest.keyring.compromise=" + code(state, "compromise"))) {
      for (String table : List.of("agent_helpers", "agent_helper_sessions", "agent_tasks", "agent_ask_permissions",
        "agent_runs"))
        assertThat(count(replaced, table)).as(table).isZero();
      assertThat(HelperTestAccess.used(replaced, session)).isEmpty();
    }
    assertThat(output).contains("Compromise procedure: 2 agent run helpers deleted").doesNotContain(session);
  }

  @Test
  void whatWasMadeWithTheKeyringOffNeverWorksOnceItIsOnAndTheCleanupDeletesIt() throws Exception {
    Path state = ownerOnlyDirectory("state");
    String database = "helper-keyring-later-" + UUID.randomUUID();
    String environmentKey = "--keynest.vault.key-hex=" + "5a".repeat(32);
    String session;
    try (var off = start(database, state, environmentKey, "--keynest.keyring.enabled=false")) {
      UUID owner = register(off);
      session = HelperTestAccess.started(off, owner, NAME);
      HelperTestAccess.allowed(off, owner, session, "deploy", UUID.randomUUID());
      assertThat(HelperTestAccess.used(off, session)).contains(Map.of("deploy", "ALLOWED"));
      assertThat(named(off, owner)).isEmpty();
      HelperTestAccess.clean(off);
      assertThat(count(off, "agent_tasks")).isEqualTo(1);
    }
    try (var on = start(database, state, environmentKey)) {
      assertThat(HelperTestAccess.used(on, session)).isEmpty();
      HelperTestAccess.clean(on);
      for (String table : List.of("agent_helpers", "agent_helper_sessions", "agent_tasks"))
        assertThat(count(on, table)).as(table).isZero();
    }
  }

  private static java.util.Set<String> named(ConfigurableApplicationContext context, UUID owner) {
    return context.getBean(HelperEndings.class).dataKeyIdsOf(owner);
  }

  private static long count(ConfigurableApplicationContext context, String table) {
    return context.getBean(JdbcTemplate.class).queryForObject("SELECT COUNT(*) FROM " + table, Long.class);
  }

  private static void pass(VaultDataKeyReseal reseal) {
    for (int batches = 0; batches < 100; batches++)
      if (reseal.runBatch().passComplete())
        return;
    throw new AssertionError("a reseal pass must end");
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
    ON.stream().filter(on -> List.of(extra).stream().noneMatch(one -> one.startsWith(on.split("=")[0] + "=")))
      .forEach(args::add);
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
