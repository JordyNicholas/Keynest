package dev.keynest.manager.keyring;

import dev.keynest.manager.ManagerApiApplication;
import dev.keynest.manager.anchor.AnchorLog;
import dev.keynest.manager.auth.AuthService;
import dev.keynest.manager.auth.UserAccount;
import dev.keynest.manager.state.StateDirectory;
import dev.keynest.manager.state.StateDirectoryLocation;
import dev.keynest.manager.testing.TestAccounts;
import dev.keynest.manager.vault.VaultService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor;
import org.springframework.scheduling.config.CronTask;
import org.springframework.scheduling.config.ScheduledTask;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR-0026 §3 with real starts: the scheduled master key rotation is registered on its cron, skipped behind the backup
 * gate, and after a confirmed backup rotates while vault writes create new data keys at the same time.
 */
@ExtendWith(OutputCaptureExtension.class)
class KeyringScheduledRotationIntegrationTest {

  private static final String ACCOUNT = "Synthetic master passphrase!42";
  /** Letters the password policy accepts as unambiguous. */
  private static final String LETTERS = "ABCDEFGHJKMNPQRSTUVWXYZ";
  private static final Pattern CODE_LINE = Pattern.compile("(?m)^code=([A-Z2-7]{16})$");

  @TempDir
  Path temp;

  @Test
  void theRotationRunsOnItsCronOnlyWithTheKeyringOnAndNotWithADash() throws IOException {
    Path state = ownerOnlyDirectory("schedule");
    try (ConfigurableApplicationContext context = start("keyring-schedule-" + UUID.randomUUID(), state)) {
      assertThat(cronTasks(context)).containsExactly("0 0 4 1 1,7 *");
    }
    try (ConfigurableApplicationContext context = start("keyring-schedule-" + UUID.randomUUID(),
      ownerOnlyDirectory("custom"), "--keynest.keyring.rotation.cron=0 30 2 * * SUN")) {
      assertThat(cronTasks(context)).containsExactly("0 30 2 * * SUN");
    }
    try (ConfigurableApplicationContext context = start("keyring-schedule-" + UUID.randomUUID(),
      ownerOnlyDirectory("off"), "--keynest.keyring.rotation.cron=-")) {
      assertThat(context.getBeansOfType(KeyringScheduledRotation.class)).hasSize(1);
      assertThat(cronTasks(context)).isEmpty();
    }
    try (ConfigurableApplicationContext context = new SpringApplicationBuilder(ManagerApiApplication.class)
      .web(WebApplicationType.NONE).run(common("keyring-schedule-off-" + UUID.randomUUID(), null,
        "--keynest.keyring.enabled=false", "--keynest.vault.key-hex=" + "ab".repeat(32)).toArray(String[]::new))) {
      assertThat(context.getBeansOfType(KeyringScheduledRotation.class)).isEmpty();
      assertThat(cronTasks(context)).isEmpty();
    }
    assertThatThrownBy(() -> start("keyring-schedule-" + UUID.randomUUID(), ownerOnlyDirectory("five"),
      "--keynest.keyring.rotation.cron=0 4 1 1,7 *")).rootCause()
      .hasMessageStartingWith("keynest.keyring.rotation.cron must be a 6-field cron expression");
  }

  @ParameterizedTest(name = "rollback anchor on: {0}")
  @ValueSource(booleans = {false, true})
  void aGatedRotationWhileTheApiServesWrites(boolean anchor, CapturedOutput output) throws Exception {
    Path state = ownerOnlyDirectory("state");
    String anchorSetting = "--keynest.vault.anchor.enabled=" + anchor;
    String database = "keyring-scheduled-" + UUID.randomUUID();
    Map<UUID, String> secrets = new ConcurrentHashMap<>();
    List<String> tokens = new ArrayList<>();
    String firstActive;
    String firstPending;

    try (ConfigurableApplicationContext first = start(database, state, anchorSetting)) {
      String token = register(first, "first");
      tokens.add(token);
      secrets.put(create(first, token, "first item", "rT5#Kp9WqZx3Mv$8"), "rT5#Kp9WqZx3Mv$8");
      firstActive = keyring(state).active().id();
      firstPending = keyring(state).pending().id();
      byte[] before = Files.readAllBytes(keyringFile(state));

      // No confirmed backup holds the pending key yet: the run is skipped with a warning, and nothing changes.
      assertThat(first.getBean(KeyringScheduledRotation.class).run())
        .isEqualTo(KeyringScheduledRotation.Result.NO_CONFIRMED_BACKUP);
      assertThat(Files.readAllBytes(keyringFile(state))).isEqualTo(before);
      assertRevealsAll(first, secrets, tokens);
    }
    assertThat(output)
      .contains("Scheduled master key rotation skipped: no confirmed backup of the Keynest state "
        + "directory holds the master key it would activate.")
      .contains("action=KEYRING_ROTATION_SCHEDULED outcome=REJECTED http_status=0");

    // The operator confirms a backup with a one-time code.
    assertThatThrownBy(() -> start(database, state, anchorSetting, "--keynest.keyring.backup-confirmed=request"))
      .rootCause().isInstanceOf(KeyringOperations.CodeIssued.class);
    String backup = code(state, "backup-confirmed");
    start(database, state, anchorSetting, "--keynest.keyring.backup-confirmed=" + backup).close();
    assertThat(keyring(state).pendingKeyBackedUp()).isTrue();

    try (ConfigurableApplicationContext running = start(database, state, anchorSetting)) {
      // New users write while the rotation runs, so new data keys are wrapped on both sides of the swap.
      AtomicBoolean writing = new AtomicBoolean(true);
      ExecutorService writers = Executors.newFixedThreadPool(3);
      List<Future<?>> futures = new ArrayList<>();
      for (int w = 0; w < 3; w++) {
        int writer = w;
        futures.add(writers.submit(() -> {
          for (int i = 0; writing.get() && i < 40; i++) {
            String token = register(running, "writer-" + writer + "-" + i);
            synchronized (tokens) {
              tokens.add(token);
            }
            String secret = "wR7#Kx" + LETTERS.charAt(writer) + "Qm" + LETTERS.charAt(i % LETTERS.length())
              + "$9vTgHpW";
            secrets.put(create(running, token, "writer item", secret), secret);
          }
          return null;
        }));
      }
      Thread.sleep(200);
      assertThat(running.getBean(KeyringScheduledRotation.class).run())
        .isEqualTo(KeyringScheduledRotation.Result.ROTATED);
      writing.set(false);
      for (Future<?> future : futures)
        future.get(2, TimeUnit.MINUTES);
      writers.shutdown();

      // Every data key, including those made during the rotation, is under the new key by the end of the run or the
      // next write: those written after the swap used it from the start.
      KeyringFile rotated = keyring(state);
      assertThat(rotated.active().id()).isEqualTo(firstPending);
      assertThat(key(rotated, firstActive).state()).isEqualTo(MasterKeyState.RETIRED);
      assertThat(
        running.getBean(JdbcTemplate.class).queryForList("SELECT wrapped_key FROM user_data_keys", byte[].class))
        .isNotEmpty()
        .allSatisfy(wrapped -> assertThat(VaultEnvelopeInventory.wrappingKeyId(wrapped)).isEqualTo(firstPending));
      assertRevealsAll(running, secrets, tokens);

      // The next run waits for a backup that holds the new pending key.
      assertThat(running.getBean(KeyringScheduledRotation.class).run())
        .isEqualTo(KeyringScheduledRotation.Result.NO_CONFIRMED_BACKUP);
    }
    assertThat(output).contains("Master key rotated on schedule: " + firstPending + " is active and " + firstActive)
      .contains("action=KEYRING_ROTATION_SCHEDULED outcome=SUCCESS http_status=0").doesNotContain(backup);
    // ADR-0026 §3 steps 3 and 4: with the anchor on, the run re-signed every log under the new key before the old key
    // retired; users who registered after the swap started their log under it.
    Map<UUID, String> logs = anchorLogKeys(state);
    if (anchor)
      assertThat(logs).hasSize(tokens.size()).containsOnlyKeys(userIds(tokens, database, state, anchorSetting))
        .allSatisfy((user, keyId) -> assertThat(keyId).isEqualTo(firstPending));
    else
      assertThat(logs).isEmpty();
    assertThat(output.getAll().contains("rollback anchor logs under the active master key " + firstPending))
      .isEqualTo(anchor);

    // A restart opens everything with the rotated keyring.
    try (ConfigurableApplicationContext restarted = start(database, state, anchorSetting)) {
      assertRevealsAll(restarted, secrets, tokens);
    }
    for (String secret : secrets.values())
      assertThat(output).doesNotContain(secret);
  }

  /** The master key each anchor log names, read from the state directory while no API holds it. */
  private static Map<UUID, String> anchorLogKeys(Path state) throws IOException {
    KeyringFile keyring = keyring(state);
    try (StateDirectory directory = StateDirectory.open(new StateDirectoryLocation(state, false))) {
      return new AnchorLog(directory, new KeyringFileAnchorKeys(keyring)).namedKeys();
    } finally {
      keyring.destroy();
    }
  }

  private static java.util.Set<UUID> userIds(List<String> tokens, String database, Path state, String anchorSetting) {
    try (ConfigurableApplicationContext context = start(database, state, anchorSetting)) {
      AuthService auth = context.getBean(AuthService.class);
      return tokens.stream().map(token -> auth.requireUser("Bearer " + token).getId())
        .collect(java.util.stream.Collectors.toSet());
    }
  }

  private static List<String> cronTasks(ConfigurableApplicationContext context) {
    return context.getBean(ScheduledAnnotationBeanPostProcessor.class).getScheduledTasks().stream()
      .map(ScheduledTask::getTask).filter(CronTask.class::isInstance).map(CronTask.class::cast)
      .filter(task -> task.getRunnable().toString().contains("KeyringScheduledRotation")).map(CronTask::getExpression)
      .toList();
  }

  private static Path keyringFile(Path state) throws IOException {
    return state.toRealPath().resolve("keyring/keyring.v1");
  }

  private static KeyringFile keyring(Path state) throws IOException {
    return KeyringFile.decode(Files.readAllBytes(keyringFile(state)));
  }

  private static MasterKey key(KeyringFile keyring, String id) {
    return keyring.keys().stream().filter(key -> key.id().equals(id)).findFirst().orElseThrow();
  }

  private static String code(Path state, String action) throws IOException {
    Matcher matcher = CODE_LINE
      .matcher(Files.readString(state.toRealPath().resolve("keyring/codes/" + action + ".code")));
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
    List<UserAccount> owners;
    synchronized (tokens) {
      owners = tokens.stream().map(token -> auth.requireUser("Bearer " + token)).toList();
    }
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
    List<String> args = common(database, state, "--keynest.keyring.enabled=true", "--keynest.vault.key-hex=");
    args.addAll(List.of(extra));
    return new SpringApplicationBuilder(ManagerApiApplication.class).web(WebApplicationType.NONE)
      .run(args.toArray(String[]::new));
  }

  private static List<String> common(String database, Path state, String... extra) {
    List<String> args = new ArrayList<>(
      List.of("--spring.datasource.url=jdbc:h2:mem:" + database + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "--keynest.vault.key-id=vault-keyring-scheduled", "--keynest.vault.allow-demo-key=false",
        "--keynest.rate-limit.enabled=false", "--spring.main.banner-mode=off",
        "--keynest.keyring.reseal.interval-millis=3600000"));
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
