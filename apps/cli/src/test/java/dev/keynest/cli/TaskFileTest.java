package dev.keynest.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** ADR-0047 §2: the rules for tasks, and that each refusal says which entry and which part is wrong. */
class TaskFileTest {
  @TempDir
  Path folder;

  private static Map<String, Object> task(Object... changes) {
    Map<String, Object> task = new LinkedHashMap<>();
    task.put("name", "deploy-website");
    task.put("program", "/usr/bin/node");
    task.put("arguments", List.of("deploy.mjs", "Ana's \u00fcber \\ \"folder\" \ud83d\ude00"));
    task.put("folder", "/home/ana/keynest-tasks");
    task.put("secrets", List.of("DEPLOY_TOKEN"));
    task.put("watch", List.of("deploy.mjs"));
    task.put("minutes", 15);
    for (int i = 0; i < changes.length; i += 2)
      if (changes[i + 1] == null)
        task.remove(changes[i]);
      else
        task.put((String) changes[i], changes[i + 1]);
    return task;
  }

  private static List<TaskFile.Task> parse(Object... tasks) throws Exception {
    return TaskFile.parse(Json.write(Map.of("tasks", List.of(tasks))), false);
  }

  private static String refused(Object... tasks) {
    return assertThrows(RunFailure.class, () -> parse(tasks)).getMessage();
  }

  @Test
  void anEntryIsReportedExactlyAsItStandsInTheFile() throws Exception {
    var task = parse(task()).getFirst();
    assertEquals(Json.read(Json.write(task())), Json.read(Json.write(task.toJson())));
    assertEquals(List.of("/usr/bin/node", "deploy.mjs", "Ana's \u00fcber \\ \"folder\" \ud83d\ude00"), task.command());
    var small = parse(task("arguments", null, "watch", null)).getFirst();
    assertEquals(List.of(), small.arguments());
    assertEquals(List.of(), small.watch());
    assertEquals(List.of(), parse());
  }

  @Test
  void eachRefusalSaysWhere() {
    Map<String, String> wrong = new LinkedHashMap<>();
    wrong.put(refused(task("name", "Deploy")), "task 1 needs a name");
    wrong.put(refused(task("name", null)), "task 1 needs a name");
    wrong.put(refused(task("shell", true)), "task 1 has a field that isn't known");
    wrong.put(refused(task(), task("name", "two", "program", "node")), "task two needs a full path as its program");
    wrong.put(refused(task("folder", "../x")), "full path as its folder");
    wrong.put(refused(task("program", "//server/share/node")), "network share");
    wrong.put(refused(task("watch", List.of("a", "\\\\server\\x"))), "watch entry 2");
    wrong.put(refused(task("watch", List.of("a", "a"))), "the same name twice");
    wrong.put(refused(task("arguments", List.of("a", "b\u202ec"))),
      "its argument 2 that can't be seen: number 2, U+202E");
    wrong.put(refused(task("arguments", List.of("line\nbreak"))), "number 5, U+000A");
    wrong.put(refused(task("arguments", List.of("no\u00a0break"))), "U+00A0");
    wrong.put(refused(task("arguments", List.of("\ud83d\ude00\u200b"))), "number 2, U+200B");
    wrong.put(refused(task("arguments", List.of("\u3164"))), "U+3164");
    wrong.put(refused(task("arguments", "deploy.mjs")), "a list as its arguments");
    wrong.put(refused(task("arguments", List.of(1))), "only text in arguments");
    wrong.put(refused(task("arguments", Collections.nCopies(101, "a"))), "101 entries in arguments");
    wrong.put(refused(task("arguments", List.of("a".repeat(4097)))), "4097 characters in its argument 1");
    wrong.put(refused(task("arguments", Collections.nCopies(5, "a".repeat(4000)))), "20000 characters together");
    wrong.put(refused(task("secrets", List.of())), "1 to 5 variable names");
    wrong.put(refused(task("secrets", List.of("LD_PRELOAD"))), "can't be used");
    wrong.put(refused(task("secrets", List.of("KEYNEST_RUN"))), "can't be used");
    wrong.put(refused(task("secrets", List.of("A", "B", "C", "D", "E", "F"))), "6 entries in secrets");
    for (Object minutes : List.of(0, 121, "5", true))
      wrong.put(refused(task("minutes", minutes)) + " " + minutes, "a whole number from 1 to 120");
    wrong.put(refused(task(), task()), "two tasks are called deploy-website");
    wrong.put(refused(IntStream.range(0, 21).mapToObj(i -> task("name", "t" + i)).toArray()), "21 tasks");
    wrong.put(refused("text"), "task 1 isn't an object");
    wrong.forEach((message, part) -> assertTrue(message.contains(part), message + " / " + part));
  }

  @Test
  void onWindowsAProgramNeedsADriveAndItsEnding() throws Exception {
    var windows = task("program", "C:\\Program Files\\nodejs\\node.exe", "folder", "C:\\Users\\Ana\\keynest-tasks",
      "watch", List.of());
    // Another system can't read such a path as a full one, and doesn't have to.
    assertEquals(1, TaskFile.parse(Json.write(Map.of("tasks", List.of(windows))), true).size());
    for (String program : List.of("C:\\tools\\deploy.ps1", "C:\\tools\\node", "/usr/bin/node", "node.exe",
      "\\\\server\\x.exe")) {
      windows.put("program", program);
      assertThrows(RunFailure.class, () -> TaskFile.parse(Json.write(Map.of("tasks", List.of(windows))), true),
        program);
    }
  }

  @Test
  void onlyAJsonFileWithTasksIsOne() throws Exception {
    Path file = folder.resolve(TaskFile.NAME);
    for (String text : List.of("", "[]", "{}", "{\"tasks\":{}}", "{\"tasks\":[],\"more\":1}",
      "{\"tasks\":[],\"tasks\":[]}", "{\"tasks\":[]} x")) {
      Files.writeString(file, text);
      assertThrows(RunFailure.class, () -> TaskFile.read(file, false), text);
    }
    Files.write(file, new byte[]{'{', (byte) 0xFF});
    assertTrue(assertThrows(RunFailure.class, () -> TaskFile.read(file, false)).getMessage().contains("UTF-8"));
    Files.write(file, new byte[600 * 1024]);
    assertTrue(assertThrows(RunFailure.class, () -> TaskFile.read(file, false)).getMessage().contains("too large"));
    assertThrows(RunFailure.class, () -> TaskFile.read(folder.resolve("gone"), false));
    Files.write(file, ("\uFEFF" + Json.write(Map.of("tasks", List.of(task())))).getBytes(StandardCharsets.UTF_8));
    assertEquals(1, TaskFile.read(file, false).size(), "as some Windows editors write it");
    assertFalse(TaskFile.read(file, false).getFirst().arguments().isEmpty());
  }
}
