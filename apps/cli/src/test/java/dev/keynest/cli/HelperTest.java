package dev.keynest.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** {@code keynest helper} against a stand-in server that can be made to lie, with real commands on this system. */
class HelperTest {
  static final boolean WINDOWS = System.getProperty("os.name").toLowerCase().startsWith("windows");
  private static final String CODE = "keynest_start_" + "c".repeat(43);
  private static final String SESSION = "keynest_helper_" + "s".repeat(43);
  private static final String SECRET = "sk_synthetic_helper_42";

  @TempDir
  Path folder;
  private HttpServer server;
  /** Everything a helper sent, as "route body". */
  private final List<String> asked = new ArrayList<>();
  /** What {@code work} names, by run. */
  private final Map<String, String> check = new LinkedHashMap<>();
  private final Map<String, String> ready = new LinkedHashMap<>();
  /** Answers by route that are given instead of the usual ones; a status and a body. */
  private final Map<String, Object[]> instead = new HashMap<>();
  private volatile Runnable atPickUp = () -> {
  };
  private final List<String> messages = new ArrayList<>();
  private final ByteArrayOutputStream out = new ByteArrayOutputStream();
  private final ByteArrayOutputStream err = new ByteArrayOutputStream();
  private Helper helper;
  private CompletableFuture<Integer> exit;

  @BeforeEach
  void serve() throws IOException {
    System.setProperty("jdk.lang.Process.allowAmbiguousCommands", "false");
    server = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
    server.setExecutor(Executors.newCachedThreadPool(task -> {
      var thread = new Thread(task);
      thread.setDaemon(true);
      return thread;
    }));
    server.createContext("/", exchange -> {
      String route = exchange.getRequestURI().getPath().replace("/api/v1/helper/", "");
      String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
      String bearer = exchange.getRequestHeaders().getFirst("Authorization");
      int status = 200;
      String answer;
      synchronized (asked) {
        if (!route.equals("work"))
          asked.add(route + " " + body);
        Object[] other = instead.get(route.replaceAll("runs/[^/]+/", ""));
        if (!route.equals("session") && !("Bearer " + SESSION).equals(bearer)) {
          status = 401;
          answer = "{\"error\":\"authentication_required\"}";
        } else if (other != null) {
          status = (int) other[0];
          answer = (String) other[1];
        } else
          answer = usual(route, body);
      }
      if (status == 0) {
        // The connection breaks after the server did its part.
        exchange.close();
        return;
      }
      byte[] bytes = answer.getBytes(StandardCharsets.UTF_8);
      exchange.sendResponseHeaders(status, bytes.length);
      exchange.getResponseBody().write(bytes);
      exchange.close();
    });
    server.start();
  }

  private String usual(String route, String body) {
    String run = route.replaceAll("runs/([^/]+)/.*", "$1");
    if (route.endsWith("/files")) {
      check.remove(run);
      return "{\"state\":\"WAITING\"}";
    }
    if (route.endsWith("/pick-up")) {
      ready.remove(run);
      atPickUp.run();
      return secrets(run, "\"DEPLOY_TOKEN\":\"" + SECRET + "\"");
    }
    return switch (route) {
      case "session" -> body.contains(CODE)
        ? "{\"session\":\"" + SESSION + "\",\"name\":\"Office\\u001b[31m PC\",\"expiresAt\":\"2027-01-02T10:00:00Z\"}"
        : "{}";
      case "tasks" -> "{\"tasks\":{\"deploy\":\"ALLOWED\",\"other\":\"NEW\"}}";
      case "work" -> "{\"check\":" + named(check) + ",\"ready\":" + named(ready) + "}";
      default -> "{}";
    };
  }

  private static String secrets(String run, String values) {
    return "{\"run\":\"" + run + "\",\"secrets\":{" + values + "}}";
  }

  private static String named(Map<String, String> runs) {
    return Json
      .write(runs.entrySet().stream().map(one -> Map.of("run", one.getKey(), "task", one.getValue())).toList());
  }

  @AfterEach
  void stop() throws Exception {
    if (helper != null) {
      helper.stop();
      exit.get(60, TimeUnit.SECONDS);
    }
    server.stop(0);
  }

  // ---- a task and a helper -------------------------------------------------------------------------------------------

  static String java() {
    return Path.of(System.getProperty("java.home"), "bin", WINDOWS ? "java.exe" : "java").toString();
  }

  /** A task that starts {@link Child} with these arguments. */
  private Map<String, Object> task(String name, String... arguments) {
    List<String> all = new ArrayList<>(List.of("-cp", System.getProperty("java.class.path"), Child.class.getName()));
    all.addAll(List.of(arguments));
    Map<String, Object> task = new LinkedHashMap<>();
    task.put("name", name);
    task.put("program", java());
    task.put("arguments", all);
    task.put("folder", folder.toString());
    task.put("secrets", List.of("DEPLOY_TOKEN"));
    task.put("watch", List.of("deploy.txt"));
    task.put("minutes", 5);
    return task;
  }

  @SafeVarargs
  private Path tasks(Map<String, Object>... tasks) throws IOException {
    Files.writeString(folder.resolve("deploy.txt"), "one");
    return Files.writeString(folder.resolve(TaskFile.NAME), Json.write(Map.of("tasks", List.of(tasks))));
  }

  private void start(Path file) throws Exception {
    start(file, () -> (path, what, alone) -> {
      // Where the tests' own Java lies is not this test's matter. FileRightsTest has the rules.
    });
  }

  private void start(Path file, RightsCheck.Look rights) throws Exception {
    Host host = new Host(Map.of("KEYNEST_URL", "http://127.0.0.1:" + server.getAddress().getPort()), WINDOWS,
      Host.current().encoding());
    helper = new Helper(host, file, List.of(), rights, new HelperServer(Http.from(host, Duration.ofSeconds(20))),
      Duration.ofMillis(50), out, err, message -> {
        synchronized (messages) {
          messages.add(message);
        }
      });
    exit = CompletableFuture.supplyAsync(() -> {
      try {
        return helper.run(() -> " " + CODE + "\n");
      } catch (RunFailure failure) {
        synchronized (messages) {
          messages.add(failure.getMessage());
        }
        return failure.exitCode();
      }
    });
  }

  private static void until(BooleanSupplier done, String what) throws InterruptedException {
    long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
    while (!done.getAsBoolean()) {
      assertTrue(System.nanoTime() < end, what);
      Thread.sleep(20);
    }
  }

  private boolean said(String text) {
    synchronized (messages) {
      return messages.stream().anyMatch(message -> message.contains(text));
    }
  }

  private List<String> asked(String route) {
    synchronized (asked) {
      return asked.stream().filter(one -> one.split(" ", 2)[0].endsWith(route)).map(one -> one.split(" ", 2)[1])
        .toList();
    }
  }

  private String run(Map<String, String> where, String task) {
    String run = UUID.randomUUID().toString();
    synchronized (asked) {
      where.put(run, task);
    }
    return run;
  }

  private void instead(String route, int status, String body) {
    synchronized (asked) {
      instead.put(route, new Object[]{status, body});
    }
  }

  private static String sha256(String text) throws Exception {
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
  }

  private String window() {
    return out.toString(StandardCharsets.UTF_8) + err.toString(StandardCharsets.UTF_8);
  }

  // ---- the whole way -------------------------------------------------------------------------------------------------

  @Test
  void anApprovedRunStartsTheOwnersCommandWithItsLoginAndTellsHowItEnded() throws Exception {
    start(tasks(task("deploy", "helper", "DEPLOY_TOKEN"), task("other", "exit", "1")));
    until(() -> said("task other: new"), "the tasks' states");
    assertTrue(said("task deploy: allowed"));
    assertTrue(said("connected as Office[31m PC until "), "nothing that a terminal acts on");
    assertEquals(Json.read(Files.readString(folder.resolve(TaskFile.NAME))), Json.read(asked("tasks").getFirst()));

    run(check, "deploy");
    until(() -> said("an agent asks to run deploy"), "the request");
    String files = asked("/files").getFirst();
    assertTrue(files.contains("\"watched\":{\"deploy.txt\":\"" + sha256("one") + "\"}"), files);

    String run = run(ready, "deploy");
    until(() -> !asked("/end").isEmpty(), "the end");
    assertEquals(files, asked("/pick-up").getFirst(), "the same look at the same files");
    assertEquals("{\"started\":true,\"exitCode\":7}", sorted(asked("/end").getFirst()));
    String window = window();
    assertTrue(window.contains("folder " + Child.escaped(folder.toRealPath().toString())), window);
    assertTrue(window.contains("input 0"), window);
    assertTrue(window.contains("run " + run), window);
    assertTrue(window.contains("DEPLOY_TOKEN=[hidden by Keynest]"), window);
    assertFalse(window.contains(SECRET), window);
    until(() -> said("deploy ended with exit code 7"), "the message");

    helper.stop();
    assertEquals(0, exit.get(60, TimeUnit.SECONDS));
    assertEquals(1, asked("end").stream().filter(String::isEmpty).count(), "the session is closed");
    synchronized (messages) {
      assertFalse(messages.toString().contains(SECRET));
    }
    assertEquals(List.of("deploy.txt", TaskFile.NAME), names(), "nothing is written to the disk");
  }

  private List<String> names() throws IOException {
    try (var files = Files.list(folder)) {
      return files.map(file -> file.getFileName().toString()).sorted().toList();
    }
  }

  /** {@code Map.of} has no order of its own. */
  private static String sorted(String json) {
    return json.replace("{\"exitCode\":7,\"started\":true}", "{\"started\":true,\"exitCode\":7}");
  }

  // ---- a server that isn't to be believed ----------------------------------------------------------------------------

  @Test
  void aServerCanOnlyNameTasksOfTheFileAndEachRunOnce() throws Exception {
    start(tasks(task("deploy", "exit", "0")));
    run(ready, "evil");
    run(check, "evil");
    until(() -> said("task deploy: allowed"), "the start");
    String run = run(ready, "deploy");
    until(() -> asked("/end").size() == 1, "the first time");
    until(() -> said("ended with exit code 0"), "its end");
    synchronized (asked) {
      ready.put(run, "deploy");
    }
    until(() -> said("already started. Nothing was started"), "the second time");
    assertEquals(1, asked("/pick-up").size(), "it isn't even asked for");
    assertFalse(said("evil"));
    synchronized (asked) {
      ready.clear();
    }
  }

  @Test
  void whateverIsWrongWithThePickUpNothingStarts() throws Exception {
    start(tasks(task("deploy", "exit", "0")));
    until(() -> said("task deploy: allowed"), "the start");
    String good = "\"DEPLOY_TOKEN\":\"" + SECRET + "\"";
    Map<String, Object[]> wrong = new LinkedHashMap<>();
    wrong.put("more variables", new Object[]{200, secrets("RUN", good + ",\"PATH\":\"/tmp\"")});
    wrong.put("fewer", new Object[]{200, secrets("RUN", "")});
    wrong.put("another", new Object[]{200, secrets("RUN", "\"OTHER\":\"" + SECRET + "\"")});
    wrong.put("no text", new Object[]{200, secrets("RUN", "\"DEPLOY_TOKEN\":1")});
    wrong.put("another run", new Object[]{200, secrets(UUID.randomUUID().toString(), good)});
    wrong.put("no JSON", new Object[]{200, "<html>"});
    wrong.put("somebody else's trouble", new Object[]{503, "<html>"});
    wrong.put("a redirect", new Object[]{302, ""});
    wrong.put("no answer", new Object[]{0, ""});
    int told = 0;
    for (var one : wrong.entrySet()) {
      String run = UUID.randomUUID().toString();
      int before = told++;
      synchronized (asked) {
        instead.put("pick-up", new Object[]{one.getValue()[0], ((String) one.getValue()[1]).replace("RUN", run)});
        ready.put(run, "deploy");
      }
      until(() -> asked("/end").size() > before, one.getKey());
      // It is still named, and not tried again.
      Thread.sleep(200);
      assertEquals(told, asked("/end").size(), one.getKey());
      assertEquals(told, asked("/pick-up").size(), one.getKey());
      synchronized (asked) {
        ready.clear();
      }
    }
    assertTrue(asked("/end").stream().allMatch("{\"started\":false}"::equals), asked("/end").toString());
    assertFalse(said("starts"));

    instead("pick-up", 409, "{\"error\":\"HELPER_RUN_WITHDRAWN\"}");
    run(ready, "deploy");
    until(() -> said("something changed since you approved it"), "a withdrawn run");
    synchronized (asked) {
      ready.clear();
    }
  }

  /** Keynest says so only when it handed over nothing, and the approval lasts for two minutes. */
  @Test
  void whenKeynestHandedOverNothingThePickUpIsTriedAgain() throws Exception {
    start(tasks(task("deploy", "exit", "0")));
    until(() -> said("task deploy: allowed"), "the start");
    instead("pick-up", 503, "{\"error\":\"HELPER_FAILED\"}");
    run(ready, "deploy");
    until(() -> asked("/pick-up").size() > 3, "several tries");
    assertTrue(asked("/end").isEmpty(), "nothing to tell");
    synchronized (messages) {
      assertEquals(1, messages.stream().filter(message -> message.contains("can't answer right now")).count());
    }
    synchronized (asked) {
      instead.clear();
    }
    until(() -> said("ended with exit code 0"), "then it runs");
  }

  @Test
  void aFileThatChangesDuringThePickUpStopsTheStart() throws Exception {
    start(tasks(task("deploy", "exit", "0")));
    atPickUp = () -> write("two");
    run(ready, "deploy");
    until(() -> asked("/end").size() == 1, "the answer");
    assertEquals("{\"started\":false}", asked("/end").getFirst());
    assertTrue(said("A file changed just now"));
  }

  private void write(String content) {
    try {
      Files.writeString(folder.resolve("deploy.txt"), content);
    } catch (IOException failed) {
      throw new java.io.UncheckedIOException(failed);
    }
  }

  @Test
  void anIdThatIsNoneAndAnAnswerThatIsNoneStartNothing() throws Exception {
    start(tasks(task("deploy", "exit", "0")));
    until(() -> said("task deploy: allowed"), "the start");
    for (String body : List.of("{\"check\":[],\"ready\":[{\"run\":\"../../run/secrets\",\"task\":\"deploy\"}]}",
      "{\"ready\":[]}", "[]", "{\"check\":[],\"ready\":[{\"run\":1,\"task\":\"deploy\"}]}")) {
      synchronized (messages) {
        messages.clear();
      }
      instead("work", 200, body);
      until(() -> said("wasn't what was asked for"), body);
      synchronized (asked) {
        instead.clear();
      }
      until(() -> said("Keynest answers again"), body);
    }
    assertTrue(asked("/pick-up").isEmpty());
  }

  // ---- the owner's file ----------------------------------------------------------------------------------------------

  @Test
  void aChangedFileIsReportedAndABrokenOneRunsNothing() throws Exception {
    Path file = tasks(task("deploy", "exit", "0"));
    start(file);
    until(() -> asked("tasks").size() == 1, "the first report");
    tasks(task("deploy", "exit", "3"));
    until(() -> asked("tasks").size() == 2, "the second");
    assertTrue(asked("tasks").getLast().contains("\"3\""));
    Files.writeString(file, "{\"tasks\": [");
    until(() -> said("isn't valid JSON"), "the message");
    run(ready, "deploy");
    Thread.sleep(300);
    assertTrue(asked("/pick-up").isEmpty());
    tasks(task("deploy", "exit", "3"));
    until(() -> asked("/end").size() == 1, "it runs once the file is right again");
  }

  @Test
  void aMissingFileStopsItsTaskAndOthersGoOn() throws Exception {
    Map<String, Object> missing = task("deploy", "exit", "0");
    missing.put("watch", List.of("deploy.txt", "gone.txt"));
    Map<String, Object> other = task("other", "exit", "0");
    other.put("watch", List.of());
    start(tasks(missing, other));
    until(() -> said("the watched file gone.txt isn't there"), "at the start");
    run(check, "deploy");
    until(() -> said("an agent asked to run deploy, and it can't"), "when it is asked for");
    assertTrue(asked("/files").isEmpty());
    run(ready, "deploy");
    until(() -> said("deploy was approved and isn't started"), "when it was approved");
    run(ready, "other");
    until(() -> asked("/end").size() == 1, "the other one");
    assertEquals(1, asked("/pick-up").size());
  }

  /** Found out before a login is handed over, and not when the command starts. */
  @Test
  void aCommandThatCannotBeStartedIsSaidAtOnce() throws Exception {
    Map<String, Object> gone = task("deploy", "exit", "0");
    gone.put("folder", folder.resolve("gone").toString());
    gone.put("watch", List.of());
    start(tasks(gone));
    until(() -> said("its folder isn't there"), "at the start");
    run(ready, "deploy");
    until(() -> said("deploy was approved and isn't started"), "when it was approved");
    assertTrue(asked("/pick-up").isEmpty());
  }

  /** ADR-0047 §6: it refuses to start, and looks again before each run. */
  @Test
  void whatOthersCanChangeIsRefusedAtTheStartAndAtEachPickUp() throws Exception {
    Path file = tasks(task("deploy", "exit", "0"));
    var shared = new java.util.concurrent.atomic.AtomicReference<String>("the task file");
    RightsCheck.Look rights = () -> (path, what, alone) -> {
      if (what.startsWith(shared.get()))
        throw new RunFailure("another account can change " + what);
    };
    for (String what : List.of("the task file", "the program of task deploy", "the folder of task deploy",
      "deploy.txt, which")) {
      shared.set(what);
      start(file, rights);
      assertEquals(125, exit.get(60, TimeUnit.SECONDS), what);
      assertTrue(said("another account can change " + what), what);
    }
    assertTrue(asked("session").isEmpty(), "before the code is asked for");
    shared.set("nothing");
    start(file, rights);
    until(() -> said("task deploy: allowed"), "the start");
    shared.set("the folder of task deploy");
    run(ready, "deploy");
    until(() -> said("deploy was approved and isn't started. Another account can change"), "the pick-up");
    assertTrue(asked("/pick-up").isEmpty());
  }

  /** Another account could take a file away for a moment, so a missing one is only as safe as its folder. */
  @Test
  void aMissingFileInAFolderOpenToOthersIsRefused() throws Exception {
    org.junit.jupiter.api.Assumptions.assumeFalse(WINDOWS);
    Path open = Files.createDirectory(folder.resolve("open"));
    Files.setPosixFilePermissions(open, java.nio.file.attribute.PosixFilePermissions.fromString("rwxrwxrwx"));
    Map<String, Object> deploy = task("deploy", "-c", "true");
    deploy.put("program", "/bin/sh");
    deploy.put("watch", List.of("open/gone.txt"));
    Path file = tasks(deploy);
    Files.setPosixFilePermissions(file, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
    Host host = Host.current();
    start(file, () -> FileRights.of(host));
    assertEquals(125, exit.get(60, TimeUnit.SECONDS));
    assertTrue(said("can change open/gone.txt"));
  }

  // ---- endings -------------------------------------------------------------------------------------------------------

  @Test
  void stoppingEndsTheCommandAndWhatItStarted() throws Exception {
    start(tasks(task("deploy", "family")));
    run(ready, "deploy");
    until(() -> window().contains("grandchild "), "the command's own programs");
    List<ProcessHandle> family = window().lines().filter(line -> line.matches("(child|grandchild) [0-9]+"))
      .map(line -> ProcessHandle.of(Long.parseLong(line.split(" ")[1])).orElseThrow()).toList();
    assertEquals(2, family.size());
    helper.stop();
    assertEquals(0, exit.get(60, TimeUnit.SECONDS));
    until(() -> family.stream().noneMatch(HelperTest::runs), "both are ended");
    assertTrue(asked("/end").getFirst().contains("\"started\":true"));
    assertEquals(1, asked("end").stream().filter(String::isEmpty).count());
  }

  /** The program that a command leaves behind keeps the login in its environment, so it doesn't live on. */
  @Test
  void whatACommandLeavesBehindIsEndedWithIt() throws Exception {
    // It would live on for longer than this test waits.
    start(tasks(task("deploy", "leave", "150")));
    run(ready, "deploy");
    until(() -> asked("/end").size() == 1, "the end");
    long left = window().lines().filter(line -> line.startsWith("left "))
      .mapToLong(line -> Long.parseLong(line.substring(5))).findFirst().orElseThrow();
    until(() -> ProcessHandle.of(left).filter(HelperTest::runs).isEmpty(), "what was left");
    assertTrue(asked("/end").getFirst().contains("\"exitCode\":0"));
  }

  @Test
  void stoppingDuringThePickUpStartsNothing() throws Exception {
    start(tasks(task("deploy", "exit", "0")));
    until(() -> said("task deploy: allowed"), "the start");
    atPickUp = () -> helper.stop();
    run(ready, "deploy");
    assertEquals(0, exit.get(60, TimeUnit.SECONDS));
    assertEquals(List.of("{\"started\":false}"), asked("/end"));
    assertFalse(said("deploy starts"));
  }

  @Test
  void stoppingDoesNotWaitForAServerThatHangs() throws Exception {
    start(tasks(task("deploy", "exit", "0")));
    until(() -> said("task deploy: allowed"), "the start");
    var hanging = new CountDownLatch(1);
    var asking = new CountDownLatch(1);
    atPickUp = () -> {
      asking.countDown();
      try {
        hanging.await(50, TimeUnit.SECONDS);
      } catch (InterruptedException over) {
        Thread.currentThread().interrupt();
      }
    };
    run(ready, "deploy");
    assertTrue(asking.await(60, TimeUnit.SECONDS));
    long begun = System.nanoTime();
    helper.stop();
    try {
      assertEquals(0, exit.get(60, TimeUnit.SECONDS));
      assertTrue(Duration.ofNanos(System.nanoTime() - begun).toSeconds() < 17, "a few seconds for each request");
    } finally {
      hanging.countDown();
    }
    assertFalse(said("deploy starts"));
  }

  private static ProcessTree tree(Duration limit, Runnable timeUp) {
    return new ProcessTree(UUID.randomUUID().toString(), limit, WINDOWS, timeUp, () -> {
    });
  }

  private CompletableFuture<Integer> run(ProcessTree tree, OutputStream window, List<String> command) {
    return CompletableFuture.supplyAsync(() -> {
      try {
        return new Runner(Host.current(), window, err, tree, message -> {
        }).run(command, List.of(), true, new Runner.Place(folder, false, Map.of()));
      } catch (RunFailure failure) {
        throw new IllegalStateException(failure);
      }
    });
  }

  private static List<String> child(String... arguments) {
    var command = new ArrayList<>(List.of(java(), "-cp", System.getProperty("java.class.path"), Child.class.getName()));
    command.addAll(List.of(arguments));
    return command;
  }

  /** A build starts thousands of short programs, and their numbers are soon another program's. */
  @Test
  void programsThatEndedAreForgotten() throws Exception {
    org.junit.jupiter.api.Assumptions.assumeFalse(WINDOWS);
    var tree = tree(Duration.ofMinutes(5), () -> {
    });
    var code = run(tree, out, List.of("/bin/sh", "-c",
      "i=0; while [ $i -lt 100 ]; do /bin/sleep 3 & i=$((i+1)); done; wait; /bin/sleep 3; exit 4"));
    until(() -> tree.known() > 50, "many at once");
    until(() -> tree.known() < 5, "they are forgotten");
    assertEquals(4, code.get(60, TimeUnit.SECONDS));
    assertTrue(tree.over());
  }

  @Test
  void aCommandEndsWithItsTimeEvenWhenTheWindowIsPaused() throws Exception {
    var paused = new CountDownLatch(1);
    var late = new CountDownLatch(1);
    var tree = tree(Duration.ofSeconds(2), () -> {
      late.countDown();
      try {
        paused.await();
      } catch (InterruptedException over) {
        Thread.currentThread().interrupt();
      }
    });
    try {
      long begun = System.nanoTime();
      int code = run(tree, out, child("sleep")).get(60, TimeUnit.SECONDS);
      assertTrue(Duration.ofNanos(System.nanoTime() - begun).toSeconds() < 15);
      assertTrue(late.await(60, TimeUnit.SECONDS));
      assertTrue(tree.over());
      assertEquals(code, tree.exitCode());
      assertFalse(code == 0);
    } finally {
      paused.countDown();
    }
  }

  /** A window that takes no output until it is told to, and what was written to it. */
  private static final class Paused extends OutputStream {
    final CountDownLatch goOn = new CountDownLatch(1);
    private final ByteArrayOutputStream shown = new ByteArrayOutputStream();

    @Override
    public void write(int one) {
      write(new byte[]{(byte) one}, 0, 1);
    }

    @Override
    public void write(byte[] bytes, int from, int length) {
      synchronized (shown) {
        shown.write(bytes, from, length);
      }
      try {
        goOn.await();
      } catch (InterruptedException over) {
        Thread.currentThread().interrupt();
      }
    }

    String shown() {
      synchronized (shown) {
        return shown.toString(StandardCharsets.US_ASCII);
      }
    }
  }

  /** The command is over, its output waits for the window, and what it left behind still has the login. */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void whatWasLeftBehindEndsWhenTheWindowIsPaused(boolean asked) throws Exception {
    var window = new Paused();
    var late = new CountDownLatch(1);
    var tree = tree(asked ? Duration.ofMinutes(5) : Duration.ofSeconds(12), late::countDown);
    var code = run(tree, window, child("leave", "150"));
    try {
      until(() -> tree.exitCode() != null && window.shown().startsWith("left "), "the command's end");
      ProcessHandle left = ProcessHandle.of(Long.parseLong(window.shown().substring(5).strip())).orElseThrow();
      assertTrue(runs(left));
      if (asked)
        tree.stop();
      until(() -> !runs(left), "what was left is ended");
      assertFalse(code.isDone());
      assertEquals(!asked, late.await(asked ? 0 : 60, TimeUnit.SECONDS));
    } finally {
      window.goOn.countDown();
    }
    assertEquals(0, code.get(60, TimeUnit.SECONDS));
  }

  @Test
  void aCommandThatEndedInTimeIsNotSaidToBeLate() throws Exception {
    var window = new Paused();
    var late = new CountDownLatch(1);
    var tree = tree(Duration.ofSeconds(8), late::countDown);
    var code = run(tree, window, child("lines", "1"));
    try {
      until(() -> tree.exitCode() != null && !window.shown().isEmpty(), "the command's end");
      assertFalse(late.await(9, TimeUnit.SECONDS));
    } finally {
      window.goOn.countDown();
    }
    assertEquals(0, code.get(60, TimeUnit.SECONDS));
    assertTrue(tree.over());
  }

  /** On Windows an old program goes on naming a parent that ended, whose number a program of the run can get. */
  @Test
  void onlyWhatTheRunStartedIsTakenForItsOwn() {
    Instant began = Instant.parse("2027-01-02T10:00:00Z");
    var openedFromOld = new Fake(5, began.plusSeconds(9), true, List.of());
    var old = new Fake(4, began.minusSeconds(900), true, List.of(openedFromOld));
    var unknown = new Fake(6, null, true, List.of());
    var grandchild = new Fake(3, began.plusSeconds(2), true, List.of());
    // It ended too, and had a number that the same old program names.
    var child = new Fake(2, began, false, List.of(grandchild, old));
    var ended = new Fake(1, null, false, List.of(old, unknown, child));
    assertEquals(Set.of(child, grandchild), below(ended, began, Optional.empty()));
    assertEquals(Set.of(grandchild), below(child, began, Optional.of(child)));
    // Another program has the number now, so nobody can tell whose the children are.
    assertEquals(Set.of(), below(ended, began, Optional.of(old)));
    assertEquals(Set.of(openedFromOld), below(old, began, Optional.of(old)));
  }

  private static Set<ProcessHandle> below(ProcessHandle one, Instant began, Optional<ProcessHandle> holder) {
    var below = new HashSet<ProcessHandle>();
    ProcessTree.addBelow(one, began, number -> holder, below);
    return below;
  }

  private record Fake(long pid, Instant start, boolean isAlive, List<ProcessHandle> below) implements ProcessHandle {
    @Override
    public Optional<ProcessHandle> parent() {
      return Optional.empty();
    }

    @Override
    public Stream<ProcessHandle> children() {
      return below.stream();
    }

    @Override
    public Stream<ProcessHandle> descendants() {
      return below.stream().flatMap(one -> Stream.concat(Stream.of(one), one.descendants()));
    }

    @Override
    public Info info() {
      return new Info() {
        @Override
        public Optional<String> command() {
          return Optional.empty();
        }

        @Override
        public Optional<String> commandLine() {
          return Optional.empty();
        }

        @Override
        public Optional<String[]> arguments() {
          return Optional.empty();
        }

        @Override
        public Optional<Instant> startInstant() {
          return Optional.ofNullable(start);
        }

        @Override
        public Optional<Duration> totalCpuDuration() {
          return Optional.empty();
        }

        @Override
        public Optional<String> user() {
          return Optional.empty();
        }
      };
    }

    @Override
    public CompletableFuture<ProcessHandle> onExit() {
      return new CompletableFuture<>();
    }

    @Override
    public boolean supportsNormalTermination() {
      return false;
    }

    @Override
    public boolean destroy() {
      return false;
    }

    @Override
    public boolean destroyForcibly() {
      return false;
    }

    @Override
    public int compareTo(ProcessHandle other) {
      return Long.compare(pid, other.pid());
    }
  }

  /** Alive, and not only waiting for its parent to notice its end. */
  private static boolean runs(ProcessHandle process) {
    if (!process.isAlive())
      return false;
    try {
      return !Files.readString(Path.of("/proc/" + process.pid() + "/stat"), StandardCharsets.ISO_8859_1)
        .contains(") Z ");
    } catch (IOException notLinuxOrOver) {
      return process.isAlive();
    }
  }

  @Test
  void aSessionThatIsOverStopsTheHelper() throws Exception {
    start(tasks(task("deploy", "exit", "0")));
    until(() -> said("task deploy: allowed"), "the start");
    instead("work", 401, "{\"error\":\"authentication_required\"}");
    assertEquals(125, exit.get(60, TimeUnit.SECONDS));
    assertTrue(said("start it again with a new start code"));
  }

  @Test
  void aServerThatIsAwayIsSaidOnce() throws Exception {
    start(tasks(task("deploy", "exit", "0")));
    until(() -> said("task deploy: allowed"), "the start");
    instead("work", 503, "");
    until(() -> said("can't answer right now"), "it is away");
    Thread.sleep(300);
    synchronized (asked) {
      instead.clear();
    }
    until(() -> said("Keynest answers again"), "it is back");
    synchronized (messages) {
      assertEquals(1, messages.stream().filter(message -> message.contains("can't answer right now")).count());
    }
  }

  @Test
  void onlyAStartCodeIsSentAndOneThatFailsSaysWhatItMayMean() throws Exception {
    Host host = new Host(Map.of("KEYNEST_URL", "http://127.0.0.1:" + server.getAddress().getPort()), WINDOWS,
      StandardCharsets.UTF_8);
    for (String wrong : new String[]{null, "", "keynest_run_" + "s".repeat(43), CODE + "x", "password"})
      assertTrue(
        assertThrows(RunFailure.class, () -> new HelperServer(Http.from(host, Duration.ofSeconds(20))).start(wrong))
          .getMessage().contains("isn't a start code"));
    assertTrue(asked("session").isEmpty());
    instead("session", 401, "{\"error\":\"HELPER_CODE_REFUSED\"}");
    assertTrue(
      assertThrows(RunFailure.class, () -> new HelperServer(Http.from(host, Duration.ofSeconds(20))).start(CODE))
        .getMessage().contains("someone else did"));
  }

  /** As its own program, with the code on its input. Skipped where others can change the tests' own Java. */
  @Test
  void theCommandAsksForItsCodeAndStopsWhenItIsAskedTo() throws Exception {
    var host = Host.current();
    try {
      var rights = FileRights.of(host);
      for (Path one : Helper.ownFiles())
        rights.check(one, "x", false);
      rights.check(Path.of(java()), "x", true);
    } catch (RunFailure shared) {
      org.junit.jupiter.api.Assumptions.abort(shared.getMessage());
    }
    Path file = tasks(task("deploy", "exit", "0"));
    var builder = new ProcessBuilder(java(), "-cp", System.getProperty("java.class.path"), Main.class.getName(),
      "helper", "--tasks", file.toString());
    builder.environment().put("KEYNEST_URL", "http://127.0.0.1:" + server.getAddress().getPort());
    builder.environment().remove("JAVA_TOOL_OPTIONS");
    builder.redirectErrorStream(true);
    Process process = builder.start();
    try (var input = process.outputWriter()) {
      input.write(CODE + "\n");
    }
    var said = new StringBuffer();
    var reading = CompletableFuture
      .runAsync(() -> process.inputReader().lines().forEach(line -> said.append(line).append('\n')));
    try {
      until(() -> said.indexOf("task deploy: allowed") >= 0 || !process.isAlive(), "the start");
      run(ready, "deploy");
      until(() -> said.indexOf("ended with exit code 0") >= 0 || !process.isAlive(), "a run");
      assertTrue(process.isAlive(), said.toString());
    } finally {
      process.toHandle().destroy();
      assertTrue(process.waitFor(60, TimeUnit.SECONDS));
    }
    reading.get(60, TimeUnit.SECONDS);
    if (!WINDOWS) {
      assertEquals(0, process.exitValue(), said.toString());
      assertEquals(1, asked("end").stream().filter(String::isEmpty).count());
    }
  }
}
