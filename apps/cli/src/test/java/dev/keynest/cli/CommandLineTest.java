package dev.keynest.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CommandLineTest {
  @TempDir
  Path folder;

  private Host windows(String pathext) {
    return new Host(Map.of("Path", folder.resolve("none") + ";;\"" + folder + "\"", "PATHEXT", pathext), true,
      StandardCharsets.UTF_8);
  }

  private String file(String name) throws Exception {
    return Files.createFile(folder.resolve(name)).toString();
  }

  @Test
  void windowsFindsACommandThroughPathAndPathext() throws Exception {
    file("npm");
    String cmd = file("npm.cmd");
    assertEquals(List.of(cmd, "\"run\""), CommandLine.of(List.of("npm", "run"), windows(".COM;.EXE;.BAT;.CMD;.JS")));
    String exe = file("npm.exe");
    assertEquals(List.of(exe, "run"), CommandLine.of(List.of("npm", "run"), windows(".COM;.EXE;.BAT;.CMD")));
    assertEquals(List.of(cmd), CommandLine.of(List.of("npm"), windows(".CMD;.EXE")));
    assertEquals(List.of(cmd), CommandLine.of(List.of("npm.cmd"), windows(".EXE;.CMD")));
    assertEquals(List.of(exe), CommandLine.of(List.of(folder.resolve("npm").toString()), windows(".EXE")));
    file("only.js");
    for (String missing : List.of("only", "nothing", "a\0b"))
      assertTrue(
        assertThrows(RunFailure.class, () -> CommandLine.of(List.of(missing), windows(".EXE;.JS"))).exitCode() >= 125);
    assertEquals(127,
      assertThrows(RunFailure.class, () -> CommandLine.of(List.of("nothing"), windows(".EXE"))).exitCode());
  }

  @Test
  void aBatchFileGetsEveryArgumentInQuotesAndRefusesWhatQuotesCannotHold() throws Exception {
    assertEquals("\"a & b | c > d ^ e !f!\"", CommandLine.forBatch("a & b | c > d ^ e !f!", 1));
    assertEquals("\"\"", CommandLine.forBatch("", 1));
    assertEquals("\"C:\\dir\\\\\"", CommandLine.forBatch("C:\\dir\\", 1));
    for (String refused : List.of("a\"b", "%PATH%", "100%", "a\nb", "a\rb")) {
      var failure = assertThrows(RunFailure.class, () -> CommandLine.forBatch(refused, 2));
      assertEquals(126, failure.exitCode());
      assertFalse(failure.getMessage().contains(refused));
    }
  }

  @Test
  void aProgramGetsAnEmptyArgumentAndNeverOneThatJavaWouldChange() throws Exception {
    assertEquals("\"\"", CommandLine.forProgram("", 1));
    assertEquals("say \"hi\"", CommandLine.forProgram("say \"hi\"", 1));
    assertThrows(RunFailure.class, () -> CommandLine.forProgram("\"hi\"", 1));
  }

  @Test
  void aCharacterTheSystemCannotPassOnStopsTheStart() {
    var plain = new Host(Map.of(), false, StandardCharsets.US_ASCII);
    for (String argument : List.of("é", "\uFFFD"))
      assertEquals(125, assertThrows(RunFailure.class, () -> CommandLine.of(List.of("x", argument), plain)).exitCode());
    var failure = assertThrows(RunFailure.class,
      () -> ChildEnvironment.prepare(new HashMap<>(), List.of(new Secret("A", "synthetic-é")), plain, message -> {
      }));
    assertTrue(failure.getMessage().contains("for A "));
    assertFalse(failure.getMessage().contains("synthetic"));
    assertThrows(RunFailure.class, () -> ChildEnvironment.prepare(new HashMap<>(), List.of(new Secret("A", "a\0b")),
      new Host(Map.of(), true, StandardCharsets.UTF_8), message -> {
      }));
  }

  @Test
  void theCommandGetsTheSecretsAndNotTheToken() throws Exception {
    var environment = new HashMap<>(Map.of("KEYNEST_TOKEN", "t", "KEYNEST_TOKEN_FILE", "f", "KEYNEST_URL", "u", "a",
      "lower", "A", "old", "JAVA_MAIN_CLASS_42", "x"));
    List<String> messages = new ArrayList<>();
    ChildEnvironment.prepare(environment, List.of(new Secret("A", "new"), new Secret("B", "b")),
      new Host(Map.of(), false, StandardCharsets.UTF_8), messages::add);
    assertEquals(Map.of("KEYNEST_URL", "u", "a", "lower", "A", "new", "B", "b"), environment);
    assertEquals(1, messages.size());
    assertTrue(messages.get(0).startsWith("A "));
  }

  @Test
  void onWindowsNamesIgnoreCase() throws Exception {
    var environment = new HashMap<>(Map.of("keynest_token", "t", "Database_Url", "old", "Path", "a;;b"));
    ChildEnvironment.prepare(environment, List.of(new Secret("DATABASE_URL", "new")),
      new Host(Map.of(), true, StandardCharsets.UTF_8), message -> {
      });
    assertEquals(Map.of("DATABASE_URL", "new", "Path", "a;;b"), environment);
  }
}
