package dev.keynest.manager;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.keynest.manager.auth.AuthService;
import dev.keynest.manager.http.ApiPaths;
import dev.keynest.manager.jobs.JobLeases;
import dev.keynest.manager.security.SecurityEventStore;
import dev.keynest.manager.testing.TestAccounts;
import dev.keynest.manager.vault.VaultExportSelection;
import dev.keynest.manager.vault.VaultExportSnapshots;
import dev.keynest.manager.vault.VaultService;
import dev.keynest.manager.vault.export.EncryptedVaultBackup;
import java.io.IOException;
import java.net.URI;
import java.util.concurrent.ThreadLocalRandom;
import java.time.ZoneOffset;
import java.time.OffsetDateTime;
import java.security.MessageDigest;
import java.nio.charset.StandardCharsets;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR-0027 required evidence 1: two whole API servers on one database, reached over HTTP like a load balancer would,
 * share sign-in budgets, known networks, rate-limit windows, restore plans, job leases and security events. With the
 * keyring on, a second process does not start while the first one runs, and starts once it stops. The claim and
 * fencing details (late renewals, old generations) are shown by {@code InstallationClaimContract}.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
abstract class TwoInstanceContract {
  private static final String PASSWORD = "Synthetic two instance passphrase!42";
  private static final String PHRASE = "Synthetic two instance backup passphrase";
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String CLAIM_TAKEN = "Installation claim taken";
  private static final String STARTED = "Started ManagerApiApplication";
  private static final String MIGRATED = "Successfully validated";
  private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
  private ConfigurableApplicationContext first;
  private ConfigurableApplicationContext second;

  @TempDir
  Path temp;

  /**
   * Spring arguments that point an instance at the database {@code name}, created on first use. Another JVM on this
   * machine must be able to open it too.
   */
  abstract List<String> database(String name) throws Exception;

  @BeforeAll
  void start() throws Exception {
    List<String> database = database("keynest_two_instances");
    String key = key();
    first = start(database, keyringOff(key));
    second = start(database, keyringOff(key));
  }

  @AfterAll
  void stop() {
    for (var context : new ConfigurableApplicationContext[]{second, first})
      if (context != null)
        context.close();
  }

  @Test
  void failuresOnOneInstanceCountOnTheOtherAndAKnownNetworkIsKnownOnBoth() throws Exception {
    String email = "two-instances-" + UUID.randomUUID() + "@example.invalid";
    first.getBean(TestAccounts.class).register(email, PASSWORD);
    assertThat(login(first, email, PASSWORD, "192.0.2.60").statusCode()).isEqualTo(200);
    assertThat(login(first, email, "wrong synthetic password", "198.51.100.61").statusCode()).isEqualTo(401);
    assertThat(login(second, email, "wrong synthetic password", "198.51.100.62").statusCode()).isEqualTo(401);
    // Two failures, one on each instance, reach the limit of two: a new network is refused on either instance.
    assertThat(login(first, email, PASSWORD, "198.51.100.63").statusCode()).isEqualTo(429);
    assertThat(login(second, email, PASSWORD, "198.51.100.64").statusCode()).isEqualTo(429);
    // The network that signed in on the first instance is known on the second.
    assertThat(login(second, email, PASSWORD, "192.0.2.60").statusCode()).isEqualTo(200);
  }

  @Test
  void oneRateLimitWindowIsSharedByBothInstances() throws Exception {
    String network = "203.0.113.50";
    for (int request = 0; request < 6; request++) {
      var instance = request % 2 == 0 ? first : second;
      assertThat(post(instance, ApiPaths.AUTH_LOGIN, "{}", null, network).statusCode()).as("request " + request)
        .isNotEqualTo(429);
    }
    assertThat(post(first, ApiPaths.AUTH_LOGIN, "{}", null, network).statusCode()).isEqualTo(429);
    assertThat(post(second, ApiPaths.AUTH_LOGIN, "{}", null, network).statusCode()).isEqualTo(429);
  }

  @Test
  void aRestorePlanMadeOnOneInstanceIsAppliedOnceOnTheOther() throws Exception {
    String file = backup();
    String bearer = "Bearer " + first.getBean(TestAccounts.class)
      .register("two-instances-restore-" + UUID.randomUUID() + "@example.invalid", PASSWORD).token();
    String network = "203.0.113.51";
    var preview = post(first, ApiPaths.VAULT_RESTORE_PREVIEW, restore(file).toString(), bearer, network);
    assertThat(preview.statusCode()).isEqualTo(200);
    String plan = JSON.readTree(preview.body()).path("planId").textValue();
    String apply = restore(file).put("accountPassword", PASSWORD).put("planId", plan).toString();
    var applied = post(second, ApiPaths.VAULT_RESTORE_APPLY, apply, bearer, network);
    assertThat(applied.statusCode()).isEqualTo(200);
    assertThat(JSON.readTree(applied.body()).path("restoredCount").intValue()).isEqualTo(1);
    var again = post(first, ApiPaths.VAULT_RESTORE_APPLY, apply, bearer, network);
    assertThat(again.statusCode()).isEqualTo(409);
    assertThat(JSON.readTree(again.body()).path("code").textValue()).isEqualTo("RESTORE_PLAN_INVALID");
    var owner = first.getBean(AuthService.class).requireUser(bearer);
    assertThat(second.getBean(VaultService.class).list(owner)).hasSize(1);
  }

  @Test
  void anInstallationWideJobRunsOnOneInstanceAtATime() throws Exception {
    var started = new CountDownLatch(1);
    var finish = new CountDownLatch(1);
    var runs = new AtomicInteger();
    String job = "two-instance-test-job";
    Duration interval = Duration.ofMinutes(1);
    var running = CompletableFuture.supplyAsync(() -> first.getBean(JobLeases.class).runExclusive(job, interval, () -> {
      runs.incrementAndGet();
      started.countDown();
      await(finish);
    }));
    assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();
    assertThat(second.getBean(JobLeases.class).runExclusive(job, interval, runs::incrementAndGet)).isFalse();
    finish.countDown();
    assertThat(running.get(10, TimeUnit.SECONDS)).isTrue();
    assertThat(runs).hasValue(1);
    // A finished run releases the lease, so the next run may land on the other instance.
    assertThat(second.getBean(JobLeases.class).runExclusive(job, interval, runs::incrementAndGet)).isTrue();
    assertThat(runs).hasValue(2);
  }

  /** ADR-0044 §3 and §4: a one-time code is claimed once, and an ending works at once, wherever the request lands. */
  @Test
  void anAgentsCodeWorksOnOneInstanceOnlyAndItsEndingOnBoth() throws Exception {
    JdbcTemplate jdbc = first.getBean(JdbcTemplate.class);
    UUID owner = UUID.randomUUID();
    var now = OffsetDateTime.now(ZoneOffset.UTC);
    jdbc.update("INSERT INTO users (id,email,password_hash,created_at,legacy_access_granted) VALUES (?,?,'x',?,TRUE)",
      owner, owner + "@example.invalid", now);
    String verifier = "synthetic-verifier-ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";
    String agent = "https://claude.ai/oauth/claude-code-client-metadata";
    String resource = "https://keynest.example/api/v1/mcp";
    for (int round = 0; round < 5; round++) {
      String code = (UUID.randomUUID().toString() + UUID.randomUUID()).replace("-", "").substring(0, 43);
      jdbc.update("INSERT INTO agent_connections (id, owner_id, client_id, name, scope, resource, return_address, "
        + "approved_at, expires_at, code_expires_at, code_digest, code_challenge) VALUES (?,?,?,'n','s',?,'a',?,?,?,?,?)",
        UUID.randomUUID(), owner, agent, resource, now, now.plusDays(1), now.plusMinutes(1), sha256(code),
        Base64.getUrlEncoder().withoutPadding().encodeToString(sha256(verifier)));
      String form = "grant_type=authorization_code&code=" + code + "&code_verifier=" + verifier + "&client_id="
        + URLEncoder.encode(agent, StandardCharsets.UTF_8) + "&resource="
        + URLEncoder.encode(resource, StandardCharsets.UTF_8);
      var one = CompletableFuture.supplyAsync(() -> exchange(first, form));
      var other = CompletableFuture.supplyAsync(() -> exchange(second, form));
      var answers = List.of(one.get(30, TimeUnit.SECONDS), other.get(30, TimeUnit.SECONDS));
      assertThat(answers).extracting(HttpResponse::statusCode).containsExactlyInAnyOrder(200, 400);
      // The second use showed that the code and its secret were both copied, so the token that was given is dead.
      String token = JSON
        .readTree(answers.stream().filter(answer -> answer.statusCode() == 200).findFirst().orElseThrow().body())
        .path("access_token").textValue();
      String ping = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\"}";
      assertThat(post(first, ApiPaths.MCP, ping, "Bearer " + token, "203.0.113.52").statusCode()).isEqualTo(401);
      assertThat(post(second, ApiPaths.MCP, ping, "Bearer " + token, "203.0.113.52").statusCode()).isEqualTo(401);
    }
  }

  private HttpResponse<String> exchange(ConfigurableApplicationContext instance, String form) {
    try {
      String port = instance.getEnvironment().getProperty("local.server.port");
      return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + ApiPaths.AGENTS_TOKEN))
        .timeout(Duration.ofSeconds(30)).header("Content-Type", "application/x-www-form-urlencoded")
        .header("X-Forwarded-For", "203.0.113." + ThreadLocalRandom.current().nextInt(100, 250))
        .POST(HttpRequest.BodyPublishers.ofString(form)).build(), HttpResponse.BodyHandlers.ofString());
    } catch (Exception failure) {
      throw new IllegalStateException(failure);
    }
  }

  private static byte[] sha256(String text) throws Exception {
    return MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.US_ASCII));
  }

  @Test
  void bothInstancesKeepTheirSecurityEventsInOneTable() throws Exception {
    JdbcTemplate jdbc = first.getBean(JdbcTemplate.class);
    flush();
    Integer before = jdbc.queryForObject("SELECT COUNT(*) FROM security_events WHERE action = 'AUTH_LOGIN'",
      Integer.class);
    String email = "two-instances-events-" + UUID.randomUUID() + "@example.invalid";
    assertThat(login(first, email, "wrong synthetic password", "198.51.100.81").statusCode()).isEqualTo(401);
    assertThat(login(second, email, "wrong synthetic password", "198.51.100.82").statusCode()).isEqualTo(401);
    // Each event is offered after the response is written, so poll until both have reached the store.
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    int added;
    do {
      flush();
      added = jdbc.queryForObject("SELECT COUNT(*) FROM security_events WHERE action = 'AUTH_LOGIN'", Integer.class)
        - before;
      if (added < 2)
        Thread.sleep(100);
    } while (added < 2 && System.nanoTime() < deadline);
    assertThat(added).isEqualTo(2);
  }

  @Test
  void aSecondKeyringProcessStartsOnlyOnceTheFirstStops() throws Exception {
    // The claim belongs to a process, so the second keyring instance must be a separate JVM, as in a real deploy.
    List<String> database = database("keynest_two_keyrings");
    Path firstState = ownerOnly(temp.resolve("first-state"));
    ConfigurableApplicationContext holder = start(database, keyringOn(firstState));
    Process successor = null;
    try {
      // The copied-directory hazard: the same keyring file, a second process, one database.
      Path secondState = ownerOnly(temp.resolve("second-state"));
      try (Stream<Path> files = Files.walk(firstState)) {
        for (Path path : files.toList()) {
          Path copy = secondState.resolve(firstState.relativize(path).toString());
          if (Files.isDirectory(path)) {
            Files.createDirectories(copy);
            Files.setPosixFilePermissions(copy, Files.getPosixFilePermissions(path));
          } else
            Files.copy(path, copy, StandardCopyOption.COPY_ATTRIBUTES);
        }
      }
      assertThat(secondState.resolve("keyring").resolve("keyring.v1")).as("the keyring file is copied").exists();
      Path log = temp.resolve("second-instance.log");
      List<String> args = new ArrayList<>(database);
      args.addAll(common());
      args.addAll(keyringOn(secondState));
      successor = launch(args, log);
      // The claim is taken after Flyway, so wait until the second process has migrated, then give it several
      // claim retries before checking that it is still waiting.
      long migrated = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
      while (!Files.readString(log).contains(MIGRATED) && successor.isAlive() && System.nanoTime() < migrated)
        Thread.sleep(250);
      assertThat(Files.readString(log)).as("the second process reaches the claim").contains(MIGRATED);
      Thread.sleep(8_000);
      assertThat(successor.isAlive()).as("the second process waits for the claim").isTrue();
      assertThat(Files.readString(log)).doesNotContain(CLAIM_TAKEN, STARTED);
      holder.close();
      holder = null;
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(90);
      while (!Files.readString(log).contains(STARTED) && successor.isAlive() && System.nanoTime() < deadline)
        Thread.sleep(500);
      assertThat(Files.readString(log)).as("the second process starts once the first stops").contains(CLAIM_TAKEN,
        STARTED);
    } finally {
      if (successor != null) {
        successor.destroy();
        if (!successor.waitFor(30, TimeUnit.SECONDS))
          successor.destroyForcibly();
      }
      if (holder != null)
        holder.close();
    }
  }

  private static Process launch(List<String> args, Path log) throws IOException {
    String java = ProcessHandle.current().info().command()
      .orElse(Path.of(System.getProperty("java.home"), "bin", "java").toString());
    List<String> command = new ArrayList<>(
      List.of(java, "-Xmx512m", "-cp", System.getProperty("java.class.path"), ManagerApiApplication.class.getName()));
    command.addAll(args);
    return new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile()).start();
  }

  private void flush() {
    first.getBean(SecurityEventStore.class).flush();
    second.getBean(SecurityEventStore.class).flush();
  }

  private String backup() throws Exception {
    var accounts = first.getBean(TestAccounts.class);
    var auth = first.getBean(AuthService.class);
    var owner = auth.requireUser("Bearer "
      + accounts.register("two-instances-source-" + UUID.randomUUID() + "@example.invalid", PASSWORD).token());
    first.getBean(VaultService.class).create(owner,
      new VaultService.CreateVaultItemRequest("Synthetic item", null, null, null, true, null, 90, 14));
    var exports = first.getBean(VaultExportSnapshots.class);
    var selection = new VaultExportSelection(VaultExportSelection.Scope.ALL, List.of());
    var payload = exports.preparePayloadForVerifiedUser(owner, selection, exports.preview(owner, selection).snapshot());
    try {
      return Base64.getEncoder()
        .encodeToString(first.getBean(EncryptedVaultBackup.class).encrypt(payload, PHRASE.toCharArray()));
    } finally {
      payload.removeAll();
    }
  }

  private static com.fasterxml.jackson.databind.node.ObjectNode restore(String file) {
    return JSON.createObjectNode().put("file", file).put("backupPassphrase", PHRASE);
  }

  private HttpResponse<String> login(ConfigurableApplicationContext instance, String email, String password,
    String network) throws Exception {
    return post(instance, ApiPaths.AUTH_LOGIN,
      JSON.createObjectNode().put("email", email).put("password", password).toString(), null, network);
  }

  private HttpResponse<String> post(ConfigurableApplicationContext instance, String path, String body,
    String authorization, String network) throws Exception {
    String port = instance.getEnvironment().getProperty("local.server.port");
    var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(30))
      .header("Content-Type", "application/json").header("X-Forwarded-For", network)
      .POST(HttpRequest.BodyPublishers.ofString(body));
    if (authorization != null)
      request.header("Authorization", authorization);
    return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
  }

  private static ConfigurableApplicationContext start(List<String> database, List<String> mode) {
    List<String> args = new ArrayList<>(database);
    args.addAll(common());
    args.addAll(mode);
    return new SpringApplicationBuilder(ManagerApiApplication.class).run(args.toArray(String[]::new));
  }

  private static List<String> common() {
    return List.of("--server.port=0", "--spring.main.banner-mode=off", "--keynest.tools.demo.enabled=false",
      "--keynest.vault.allow-demo-key=false", "--keynest.rate-limit.enabled=true", "--keynest.rate-limit.limit=6",
      "--keynest.rate-limit.trusted-proxies=127.0.0.1/32", "--keynest.login-throttle.failure-limit=2",
      "--keynest.login-throttle.cooldown-seconds=30");
  }

  private static List<String> keyringOff(String key) {
    return List.of("--keynest.keyring.enabled=false", "--keynest.vault.key-hex=" + key,
      "--keynest.vault.key-id=two-instances", "--keynest.browser-session.enabled=true",
      "--keynest.browser-session.origin=https://keynest.example", "--keynest.agent-tools.enabled=true");
  }

  private static List<String> keyringOn(Path state) {
    return List.of("--keynest.keyring.enabled=true", "--keynest.vault.key-hex=", "--keynest.vault.key-id=two-keyrings",
      "--keynest.state-dir=" + state);
  }

  private static Path ownerOnly(Path path) throws IOException {
    Files.createDirectory(path);
    Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwx------"));
    return path;
  }

  private static void await(CountDownLatch latch) {
    try {
      if (!latch.await(30, TimeUnit.SECONDS))
        throw new IllegalStateException("test job was never released");
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }

  private static String key() {
    byte[] bytes = new byte[32];
    new SecureRandom().nextBytes(bytes);
    try {
      return HexFormat.of().formatHex(bytes);
    } finally {
      Arrays.fill(bytes, (byte) 0);
    }
  }
}
