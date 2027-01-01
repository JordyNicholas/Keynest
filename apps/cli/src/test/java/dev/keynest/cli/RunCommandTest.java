package dev.keynest.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.lang.management.ManagementFactory;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** {@code keynest run} as its own process, against a stand-in server, on whatever system the tests run on. */
class RunCommandTest {
  private static final boolean WINDOWS = System.getProperty("os.name").toLowerCase().startsWith("windows");
  private static final String TOKEN = "keynest_run_" + "s".repeat(43);
  private static final String VALUE = "synthetic \"quoted\"\nsecond line";
  private static final String GOOD = "{\"token\":{\"name\":\"Deploy\",\"expiresAt\":\"2027-01-01T00:00:00Z\"},"
    + "\"secrets\":[{\"name\":\"DATABASE_PASSWORD\",\"value\":\"synthetic \\\"quoted\\\"\\nsecond line\"},"
    + "{\"name\":\"API_KEY\",\"value\":\"sk_synthetic_42\"}]}";

  static {
    // As in Main.
    System.setProperty("jdk.lang.Process.allowAmbiguousCommands", "false");
  }

  private static final Object[] NUMBERS = java.util.stream.IntStream.range(0, 25).boxed().toArray();

  @TempDir
  Path folder;
  private HttpServer server;
  private volatile int status = 200;
  private volatile String body = GOOD;
  private volatile byte[] raw;
  private final Map<String, String> headers = new HashMap<>();
  private final List<String> seen = new ArrayList<>();
  private final AtomicInteger requests = new AtomicInteger();

  @BeforeEach
  void serve() throws IOException {
    start(HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0));
  }

  private void start(HttpServer created) {
    server = created;
    server.setExecutor(Executors.newCachedThreadPool(task -> {
      var thread = new Thread(task);
      thread.setDaemon(true);
      return thread;
    }));
    server.createContext("/", exchange -> {
      requests.incrementAndGet();
      synchronized (seen) {
        seen.add(exchange.getRequestMethod() + " " + exchange.getRequestURI() + " "
          + exchange.getRequestHeaders().getFirst("Authorization") + " "
          + exchange.getRequestBody().readAllBytes().length);
      }
      headers.forEach(exchange.getResponseHeaders()::set);
      byte[] bytes = raw != null ? raw : body.getBytes(StandardCharsets.UTF_8);
      exchange.sendResponseHeaders(status, bytes.length);
      exchange.getResponseBody().write(bytes);
      exchange.close();
    });
    server.start();
  }

  @AfterEach
  void stop() {
    server.stop(0);
  }

  private record Result(int code, String out, String err) {
  }

  private static String java() {
    return Path.of(System.getProperty("java.home"), "bin", WINDOWS ? "java.exe" : "java").toString();
  }

  private static List<String> keynest(String... args) {
    List<String> line = new ArrayList<>(List.of(java()));
    // The coverage agent, when there is one, so what runs in this process counts too.
    ManagementFactory.getRuntimeMXBean().getInputArguments().stream()
      .filter(argument -> argument.startsWith("-javaagent:")).forEach(line::add);
    line.addAll(List.of("-cp", System.getProperty("java.class.path"), Main.class.getName()));
    addTo(line, args);
    return line;
  }

  /** {@code keynest run -- } the test's own command. */
  private static List<String> child(String... args) {
    List<String> line = keynest("run", "--", java(), "-cp", System.getProperty("java.class.path"),
      Child.class.getName());
    addTo(line, args);
    return line;
  }

  /** This test starts keynest with Java too, so on Windows it needs the same care with quotes that keynest takes. */
  private static void addTo(List<String> line, String... args) {
    for (String argument : args)
      try {
        line.add(WINDOWS ? CommandLine.forProgram(argument, 1) : argument);
      } catch (RunFailure impossible) {
        throw new IllegalArgumentException(impossible);
      }
  }

  private ProcessBuilder prepared(List<String> line) {
    var builder = new ProcessBuilder(line);
    var environment = builder.environment();
    environment.keySet().removeIf(name -> name.startsWith("KEYNEST_") || name.equals("JAVA_TOOL_OPTIONS")
      || name.equals("CI") || name.equals("LC_ALL"));
    environment.put("KEYNEST_URL", "http://127.0.0.1:" + server.getAddress().getPort() + "/");
    environment.put("KEYNEST_TOKEN", TOKEN);
    if (!WINDOWS)
      environment.put("LC_ALL", "C.UTF-8");
    return builder;
  }

  private Result run(List<String> line, String... environment) throws Exception {
    var builder = prepared(line);
    for (int i = 0; i < environment.length; i += 2) {
      String name = environment[i];
      if (WINDOWS)
        builder.environment().keySet().removeIf(name::equalsIgnoreCase);
      builder.environment().put(name, environment[i + 1]);
    }
    return result(builder.start(), "");
  }

  private static Result result(Process process, String input) throws Exception {
    try (var pool = Executors.newFixedThreadPool(2)) {
      var out = pool.submit(() -> text(process.getInputStream()));
      var err = pool.submit(() -> text(process.getErrorStream()));
      try (var in = process.getOutputStream()) {
        in.write(input.getBytes(StandardCharsets.US_ASCII));
      } catch (IOException ended) {
        // It didn't read its input.
      }
      assertTrue(process.waitFor(60, TimeUnit.SECONDS));
      var result = new Result(process.exitValue(), out.get(), err.get());
      assertFalse(result.err().contains(TOKEN));
      assertFalse(result.out().contains(TOKEN));
      return result;
    }
  }

  private static String text(InputStream in) throws IOException {
    return new String(in.readAllBytes(), StandardCharsets.UTF_8).replace("\r\n", "\n");
  }

  // ---- the command ---------------------------------------------------------------------------------------------------

  @Test
  void theCommandGetsTheSecretsItsArgumentsItsInputAndEndsWithItsOwnCode() throws Exception {
    var environment = run(child("env", "DATABASE_PASSWORD", "API_KEY", "KEYNEST_TOKEN", "KEYNEST_URL", "KEPT"), "KEPT",
      "yes", "API_KEY", "older");
    assertEquals(0, environment.code(), environment.err());
    assertTrue(environment.out().contains("DATABASE_PASSWORD=synthetic \"quoted\"{000a}second line\n"),
      environment.out());
    assertTrue(environment.out().contains("KEYNEST_TOKEN=(none)\n"));
    assertTrue(environment.out().contains("KEPT=yes\n"));
    assertTrue(environment.err().contains("API_KEY was already set"));
    assertEquals(List.of("POST /api/v1/run/secrets Bearer " + TOKEN + " 0"), seen);

    // Not a bare * on Windows, where every java.exe replaces it with file names.
    String star = WINDOWS ? "a *" : "*";
    var arguments = run(
      child("args", "a b", "", "tab\there", "say \"hi\"", "C:\\dir\\", "a&b|c", star, "$HOME", "%PATH%"));
    assertEquals("<a b>\n<>\n<tab{0009}here>\n<say \"hi\">\n<C:\\dir\\>\n<a&b|c>\n<" + star + ">\n<$HOME>\n<%PATH%>\n",
      arguments.out());
    assertEquals("read typed\n", result(prepared(child("input")).start(), "typed\n").out());
    assertEquals(7, run(child("exit", "7")).code());
  }

  @Test
  void capturedOutputHidesTheSecretsUnlessTheOwnerSaysNo() throws Exception {
    var hidden = run(child("print", "API_KEY"));
    assertEquals("[hidden by Keynest]\n", hidden.out());
    assertEquals("[hidden by Keynest]\n", hidden.err());
    var shown = keynest("run", "--no-masking", "--", java(), "-cp", System.getProperty("java.class.path"),
      Child.class.getName(), "print", "API_KEY");
    assertEquals("sk_synthetic_42\n", run(shown).out());
    assertFalse(run(child("print", "DATABASE_PASSWORD")).out().contains("second line"));
  }

  /** A pager or a slow log collector still gets every line, long after the command has ended. */
  @Test
  void aSlowReaderLosesNothing() throws Exception {
    Process process = prepared(child("lines", "20000")).start();
    var said = new StringBuilder();
    try (var out = process.getInputStream()) {
      byte[] buffer = new byte[8192];
      for (int length; (length = out.read(buffer)) >= 0;) {
        said.append(new String(buffer, 0, length, StandardCharsets.US_ASCII));
        Thread.sleep(300);
      }
    }
    assertTrue(process.waitFor(20, TimeUnit.SECONDS));
    assertEquals(0, process.exitValue());
    assertEquals(20000, said.toString().lines().count());
    assertTrue(said.toString().strip().endsWith("line 19999"));
  }

  /** As with {@code keynest run -- yes | head -1}. */
  @Test
  void aCommandHearsThatNobodyReadsItsOutput() throws Exception {
    Process process = prepared(child("endless")).start();
    var out = process.inputReader(StandardCharsets.US_ASCII);
    assertEquals("again", out.readLine());
    out.close();
    assertTrue(process.waitFor(20, TimeUnit.SECONDS));
    assertEquals(44, process.exitValue());
  }

  /** As with {@code exec > >(tee log)}: the command ends, and something it started still passes its output on. */
  @Test
  void outputThatComesAfterTheCommandEndedIsNotLost() throws Exception {
    assumeTrue(!WINDOWS);
    // Without a pipe of our own, a command that ends at once can be faster than Java.
    String before = Files.isDirectory(Path.of("/proc/self/fd")) ? "" : "sleep 0.3; ";
    for (int round = 0; round < 6; round++) {
      var all = run(
        keynest("run", "--", "/bin/sh", "-c", before + "{ sleep 0.3; echo late; echo later >&2; } & echo first"));
      assertEquals("first\nlate\n", all.out());
      assertEquals("later\n", all.err());
    }
  }

  /** It can't wait for the end of output that has none. */
  @Test
  void aLeftoverThatNeverStopsWritingDoesNotKeepKeynest() throws Exception {
    assumeTrue(!WINDOWS);
    var endless = run(keynest("run", "--", "/bin/sh", "-c", "while echo again; do :; done & echo first"));
    assertEquals(0, endless.code());
    assertTrue(endless.out().contains("first"));
  }

  /** In whatever language the system says it. */
  @Test
  void aReaderThatLeftIsNotAFailure() throws Exception {
    assumeTrue(!WINDOWS);
    var pipe = java.nio.channels.Pipe.open();
    pipe.source().close();
    var left = org.junit.jupiter.api.Assertions.assertThrows(IOException.class,
      () -> pipe.sink().write(java.nio.ByteBuffer.allocate(1)));
    pipe.sink().close();
    assertTrue(OutputPipe.nobodyReads(left));
    assertFalse(OutputPipe.nobodyReads(new IOException("No space left on device")));
    assertFalse(OutputPipe.nobodyReads(new IOException()));
  }

  @Test
  void outputThatCannotBeWrittenIsNotSuccess() throws Exception {
    assumeTrue(Files.exists(Path.of("/dev/full")));
    Process process = prepared(child("env", "KEPT")).redirectOutput(Path.of("/dev/full").toFile()).start();
    String said = text(process.getErrorStream());
    assertTrue(process.waitFor(20, TimeUnit.SECONDS));
    assertEquals(125, process.exitValue(), said);
    assertTrue(said.contains("couldn't be written"), said);
  }

  @Test
  void aProgramTheCommandLeftRunningDoesNotKeepKeynest() throws Exception {
    long started = System.nanoTime();
    var builder = prepared(child("leave"));
    Path out = folder.resolve("out");
    builder.redirectOutput(out.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD);
    Process process = builder.start();
    assertTrue(process.waitFor(15, TimeUnit.SECONDS));
    assertTrue(System.nanoTime() - started < 15_000_000_000L);
    assertEquals(0, process.exitValue());
    String said = Files.readString(out).strip();
    assertTrue(said.startsWith("left "), said);
    var left = ProcessHandle.of(Long.parseLong(said.substring("left ".length()))).orElseThrow();
    assertTrue(left.isAlive());
    left.destroyForcibly();
    left.onExit().get(10, TimeUnit.SECONDS);
  }

  @Test
  void aCommandThatIsMissingOrMayNotRunHasItsOwnCode() throws Exception {
    assertEquals(127, run(keynest("run", "--", "keynest-no-such-command")).code());
    assertEquals(127, run(keynest("run", "--", folder.resolve("missing").toString())).code());
    assumeTrue(!WINDOWS);
    Path file = Files.writeString(folder.resolve("not executable"), "#!/bin/sh\n");
    assertEquals(126, run(keynest("run", "--", file.toString())).code());
    assertTrue(file.toFile().setExecutable(true));
    assertEquals(0, run(keynest("run", "--", file.toString())).code());
  }

  @Test
  void aStopSignalReachesTheCommandAndItsCodeComesBack() throws Exception {
    assumeTrue(!WINDOWS);
    for (String signal : List.of("TERM", "HUP")) {
      Process process = prepared(child("wait")).start();
      BufferedReader out = process.inputReader(StandardCharsets.UTF_8);
      assertTrue(out.readLine().startsWith("ready "));
      assertEquals(0, new ProcessBuilder("kill", "-" + signal, String.valueOf(process.pid())).start().waitFor());
      assertEquals("asked to stop", out.readLine());
      assertTrue(process.waitFor(20, TimeUnit.SECONDS));
      assertEquals(43, process.exitValue(), signal);
    }
  }

  /** {@code setsid} takes the terminal away, so Ctrl+C's signal has to be passed on; the exit code is the command's. */
  @Test
  void withoutATerminalAnInterruptIsPassedOn() throws Exception {
    assumeTrue(!WINDOWS && Files.isExecutable(Path.of("/usr/bin/setsid")));
    List<String> line = new ArrayList<>(List.of("/usr/bin/setsid", "--wait"));
    line.addAll(child("wait"));
    Process process = prepared(line).start();
    BufferedReader out = process.inputReader(StandardCharsets.UTF_8);
    long command = Long.parseLong(out.readLine().substring("ready ".length()));
    long keynest = ProcessHandle.of(command).orElseThrow().parent().orElseThrow().pid();
    assertEquals(0, new ProcessBuilder("kill", "-INT", String.valueOf(keynest)).start().waitFor());
    assertEquals("asked to stop", out.readLine());
    assertTrue(process.waitFor(20, TimeUnit.SECONDS));
    assertEquals(43, process.exitValue());
  }

  /** The same line at a real terminal, which {@code script} provides on Linux. */
  private Process atATerminal(Map<String, String> environment, List<String> line) throws IOException {
    String quoted = String.join(" ", line.stream().map(part -> "'" + part.replace("'", "'\\''") + "'").toList());
    var builder = prepared(List.of("/usr/bin/script", "-qefc", quoted, "/dev/null"));
    environment.forEach((name, value) -> {
      if (value.isEmpty())
        builder.environment().remove(name);
      else
        builder.environment().put(name, value);
    });
    return builder.redirectErrorStream(true).start();
  }

  private static void assumeScript() {
    assumeTrue(System.getProperty("os.name").equals("Linux") && Files.isExecutable(Path.of("/usr/bin/script")));
  }

  @Test
  void atATerminalNothingIsHiddenUnlessThisIsCi() throws Exception {
    assumeScript();
    String shown = text(atATerminal(Map.of(), child("print", "API_KEY")).getInputStream());
    assertTrue(shown.contains("sk_synthetic_42"), shown);
    String hidden = text(atATerminal(Map.of("CI", "true"), child("print", "API_KEY")).getInputStream());
    assertFalse(hidden.contains("sk_synthetic_42"), hidden);
    assertTrue(hidden.contains("[hidden by Keynest]"), hidden);
  }

  @Test
  void atATerminalTheTokenIsAskedForAndNotShown() throws Exception {
    assumeScript();
    Process process = atATerminal(Map.of("KEYNEST_TOKEN", ""), child("env", "KEPT", "KEYNEST_TOKEN"));
    var out = process.getInputStream();
    var said = new StringBuilder();
    while (!said.toString().endsWith("Run token: ")) {
      int next = out.read();
      assertTrue(next >= 0, said.toString());
      said.append((char) next);
    }
    process.getOutputStream().write((TOKEN + "\n").getBytes(StandardCharsets.US_ASCII));
    process.getOutputStream().flush();
    said.append(text(out));
    assertEquals(0, process.waitFor(), said.toString());
    assertFalse(said.toString().contains(TOKEN));
    assertTrue(said.toString().contains("KEYNEST_TOKEN=(none)"), said.toString());
  }

  @Test
  void ctrlCAtATerminalReachesTheCommandOnceAndKeynestWaits() throws Exception {
    assumeScript();
    for (String ci : List.of("", "true")) {
      Process process = atATerminal(Map.of("CI", ci), child("interrupts"));
      BufferedReader out = process.inputReader(StandardCharsets.UTF_8);
      assertTrue(out.readLine().startsWith("ready"));
      process.getOutputStream().write(3);
      process.getOutputStream().flush();
      assertTrue(out.readLine().endsWith("interrupted 1"));
      assertTrue(process.waitFor(20, TimeUnit.SECONDS));
      assertEquals(43, process.exitValue());
    }
  }

  @Test
  void aSecretTheSystemCannotPassOnStopsTheStart() throws Exception {
    assumeTrue(!WINDOWS && !System.getProperty("os.name").startsWith("Mac"));
    body = GOOD.replace("sk_synthetic_42", "synthetic-\\u00e9");
    assertTrue(run(child("env", "API_KEY")).out().contains("API_KEY=synthetic-{00e9}"));
    var refused = run(child("env", "API_KEY"), "LC_ALL", "C");
    assertEquals(125, refused.code());
    assertTrue(refused.err().contains("API_KEY"));
    assertFalse(refused.err().contains("synthetic"));
    assertEquals("", refused.out());
  }

  @Test
  void aBatchFileGetsDifficultArgumentsUnchanged() throws Exception {
    assumeTrue(WINDOWS);
    Path batch = Files.writeString(folder.resolve("tool with space.cmd"), "@echo off\r\n\"" + java() + "\" -cp \""
      + System.getProperty("java.class.path") + "\" " + Child.class.getName() + " args %*\r\n");
    var passed = run(
      keynest("run", "--", batch.toString(), "a b", "", "a&echo pwned", "^|<>()!x!", "C:\\dir\\", "x,y;z=1"));
    assertEquals("<a b>\n<>\n<a&echo pwned>\n<^|<>()!x!>\n<C:\\dir\\>\n<x,y;z=1>\n", passed.out(), passed.err());
    var byName = run(keynest("run", "--", "tool with space", "one"), "Path", folder + ";" + System.getenv("Path"));
    assertEquals("<one>\n", byName.out(), byName.err());
    assertEquals(126, run(keynest("run", "--", batch.toString(), "%PATH%")).code());
  }

  // ---- the server ----------------------------------------------------------------------------------------------------

  @Test
  void eachRefusalStartsNothingAndSaysWhatToDo() throws Exception {
    refused(401, "{\"error\":\"authentication_required\"}", "expired or been revoked");
    refused(404, "{\"error\":\"RUN_TOKENS_DISABLED\"}", "turned off");
    refused(404, "<html>", "no Keynest with run tokens");
    refused(409, "{\"error\":\"RUN_SECRET_UNAVAILABLE\",\"variables\":[\"API_KEY\",\"bad name\"]}", ": API_KEY.");
    headers.put("Retry-After", "60");
    refused(429, "{\"error\":\"RUN_RATE_LIMITED\"}", "in 60 seconds");
    refused(503, "{\"error\":\"RUN_UNAVAILABLE\"}", "Try again later");
    refused(500, "", "HTTP 500");
    refused(200, "<html>", "isn't Keynest's");
    refused(200, "{\"secrets\":[]}", "isn't Keynest's");
    refused(200, "{\"secrets\":[{\"name\":\"A\",\"value\":7}]}", "isn't Keynest's");
    refused(200, "{\"secrets\":[{\"name\":\"LD_PRELOAD\",\"value\":\"synthetic\"}]}", "isn't allowed");
    refused(200, "{\"secrets\":[{\"name\":\"A\",\"value\":\"synthetic\"},{\"name\":\"A\",\"value\":\"synthetic\"}]}",
      "isn't allowed");
    refused(200, "{\"secrets\":[" + "{\"name\":\"A%d\",\"value\":\"synthetic\"},".repeat(25).formatted(NUMBERS)
      + "{\"name\":\"LAST\",\"value\":\"synthetic\"}]}", "isn't Keynest's");
    headers.put("Location", "http://127.0.0.1:" + server.getAddress().getPort() + "/elsewhere");
    refused(307, "", "doesn't follow");
    assertEquals(14, requests.get(), "one request each: no second try and no redirect followed");
  }

  private void refused(int answer, String text, String message) throws Exception {
    status = answer;
    body = text;
    var result = run(child("env", "API_KEY"));
    assertEquals(125, result.code(), result.err());
    assertEquals("", result.out());
    assertTrue(result.err().contains(message), result.err());
    assertFalse(result.err().contains("synthetic"));
  }

  @Test
  void anAddressThatIsWrongOrDownStartsNothing() throws Exception {
    server.stop(0);
    var down = run(child("env", "API_KEY"));
    assertEquals(125, down.code());
    assertTrue(down.err().contains("can't reach 127.0.0.1"), down.err());
    var plain = run(child("env", "API_KEY"), "KEYNEST_URL", "http://keynest.example.com");
    assertEquals(125, plain.code());
    assertTrue(plain.err().contains("must start with https://"), plain.err());
    assertEquals(0, requests.get());
  }

  /** The token must never travel over plain http, or to a place that only looks like this machine. */
  @Test
  void onlyHttpsOrThisMachineAndOnlyAnAddress() throws Exception {
    for (String good : List.of("https://keynest.example.com", "HTTPS://keynest.example.com/",
      "https://10.0.0.1:8443/base//", "http://localhost:8080", "http://LOCALHOST", "http://127.0.0.1:8080",
      "http://[::1]:8080"))
      assertTrue(KeynestServer.route(good).getPath().endsWith("/api/v1/run/secrets"), good);
    assertEquals("https://10.0.0.1:8443/base/api/v1/run/secrets",
      KeynestServer.route("https://10.0.0.1:8443/base//").toString());
    var https = "must start with https://";
    var only = "may hold only the address";
    var no = "isn't a web address";
    Map.ofEntries(Map.entry("http://keynest.example.com", https), Map.entry("http://127.0.0.1.example.com", https),
      Map.entry("http://localhost.example.com", https), Map.entry("http://0.0.0.0", https),
      Map.entry("http://10.0.0.1", https), Map.entry("http://localhost@example.com", only),
      Map.entry("https://user@localhost", only), Map.entry("https://localhost/?a", only),
      Map.entry("https://localhost/#a", only), Map.entry("keynest.example.com", no), Map.entry("ftp://localhost", no),
      Map.entry("https://", no), Map.entry("https://a b", no)).forEach((wrong, message) -> {
        var failure = org.junit.jupiter.api.Assertions.assertThrows(RunFailure.class, () -> KeynestServer.route(wrong),
          wrong);
        assertTrue(failure.getMessage().contains(message), wrong + ": " + failure.getMessage());
      });
  }

  @Test
  void aSecretThatIsNotProperTextIsRefusedAndNotChanged() throws Exception {
    raw = "{\"secrets\":[{\"name\":\"API_KEY\",\"value\":\"synthetic-\u00e9\"}]}".getBytes(StandardCharsets.ISO_8859_1);
    var result = run(child("env", "API_KEY"));
    assertEquals(125, result.code());
    assertTrue(result.err().contains("isn't Keynest's"), result.err());
  }

  @Test
  void aSlowServerHasUntilTheLimitAndNoLonger() throws Exception {
    server.removeContext("/");
    server.createContext("/", exchange -> {
      // The headers at once, then a body that never ends.
      exchange.sendResponseHeaders(200, 0);
      exchange.getResponseBody().write('{');
      exchange.getResponseBody().flush();
      try {
        Thread.sleep(10_000);
      } catch (InterruptedException stopped) {
        Thread.currentThread().interrupt();
      }
    });
    var host = new Host(Map.of("KEYNEST_URL", "http://localhost:" + server.getAddress().getPort()), false,
      StandardCharsets.UTF_8);
    long started = System.nanoTime();
    var failure = org.junit.jupiter.api.Assertions.assertThrows(RunFailure.class,
      () -> KeynestServer.from(host, java.time.Duration.ofSeconds(1)).secrets(TOKEN));
    assertTrue(failure.getMessage().contains("within 1 seconds"), failure.getMessage());
    assertTrue(System.nanoTime() - started < 5_000_000_000L);
  }

  @Test
  void aCertificateFromTheOwnersAuthorityIsTrustedOnlyWhenNamed() throws Exception {
    server.stop(0);
    Path keys = folder.resolve("keys.p12");
    Path certificate = folder.resolve("ca.pem");
    keytool("-genkeypair", "-keyalg", "EC", "-alias", "k", "-dname", "CN=localhost", "-ext",
      "san=dns:localhost,ip:127.0.0.1", "-keystore", keys.toString(), "-storetype", "PKCS12", "-storepass",
      "synthetic");
    keytool("-exportcert", "-rfc", "-alias", "k", "-keystore", keys.toString(), "-storepass", "synthetic", "-file",
      certificate.toString());
    KeyStore store = KeyStore.getInstance("PKCS12");
    try (InputStream in = Files.newInputStream(keys)) {
      store.load(in, "synthetic".toCharArray());
    }
    var managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
    managers.init(store, "synthetic".toCharArray());
    SSLContext context = SSLContext.getInstance("TLS");
    context.init(managers.getKeyManagers(), null, null);
    var https = HttpsServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
    https.setHttpsConfigurator(new HttpsConfigurator(context));
    start(https);
    String port = String.valueOf(https.getAddress().getPort());

    var untrusted = run(child("env", "API_KEY"), "KEYNEST_URL", "https://localhost:" + port);
    assertEquals(125, untrusted.code());
    assertTrue(untrusted.err().contains("KEYNEST_CA_FILE"), untrusted.err());
    var trusted = run(child("env", "API_KEY"), "KEYNEST_URL", "https://localhost:" + port, "KEYNEST_CA_FILE",
      certificate.toString());
    assertEquals(0, trusted.code(), trusted.err());
    assertEquals(1, requests.get());
    var notOne = run(child("env", "API_KEY"), "KEYNEST_URL", "https://localhost:" + port, "KEYNEST_CA_FILE",
      keys.toString());
    assertEquals(125, notOne.code());
  }

  private static void keytool(String... args) throws Exception {
    List<String> line = new ArrayList<>(
      List.of(Path.of(System.getProperty("java.home"), "bin", WINDOWS ? "keytool.exe" : "keytool").toString()));
    line.addAll(List.of(args));
    var process = new ProcessBuilder(line).redirectErrorStream(true).start();
    process.getOutputStream().close();
    String output = text(process.getInputStream());
    assertEquals(0, process.waitFor(), output);
  }
}
