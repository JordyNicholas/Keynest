package dev.keynest.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TokenSourceTest {
  private static final String TOKEN = "keynest_run_" + "aB-_9".repeat(8) + "xyz";
  @TempDir
  Path folder;
  private final List<String> warnings = new ArrayList<>();

  private String read(Map<String, String> environment, String chosen) throws RunFailure {
    return new TokenSource(new Host(environment, false, StandardCharsets.UTF_8), () -> null, warnings::add)
      .read(chosen);
  }

  private String file(byte[] content) throws IOException {
    Path file = Files.createTempFile(folder, "t", null);
    Files.write(file, content);
    return file.toString();
  }

  @Test
  void theOptionWinsOverTheVariableAndTheVariableOverTheFileItNames() throws Exception {
    String file = file(TOKEN.getBytes(StandardCharsets.UTF_8));
    String other = "keynest_run_" + "z".repeat(43);
    assertEquals(TOKEN, read(Map.of("KEYNEST_TOKEN", other), file));
    assertEquals(other, read(Map.of("KEYNEST_TOKEN", other, "KEYNEST_TOKEN_FILE", file), null));
    assertEquals(TOKEN, read(Map.of("KEYNEST_TOKEN", "", "KEYNEST_TOKEN_FILE", file), null));
  }

  @Test
  void everyWayAnEditorOrShellWritesTheFile() throws Exception {
    for (String end : List.of("", "\n", "\r\n", " \r\n\r\n")) {
      assertEquals(TOKEN, read(Map.of(), file((TOKEN + end).getBytes(StandardCharsets.UTF_8))));
      assertEquals(TOKEN, read(Map.of(), file(("\uFEFF" + TOKEN + end).getBytes(StandardCharsets.UTF_8))));
      assertEquals(TOKEN, read(Map.of(), file(("\uFEFF" + TOKEN + end).getBytes(StandardCharsets.UTF_16LE))));
      assertEquals(TOKEN, read(Map.of(), file(("\uFEFF" + TOKEN + end).getBytes(StandardCharsets.UTF_16BE))));
    }
  }

  /** As with {@code --token-file <(command)}. */
  @Test
  void aPipeWorksAsATokenFile() throws Exception {
    assumeTrue(Files.isExecutable(Path.of("/usr/bin/mkfifo")));
    String pipe = folder.resolve("pipe").toString();
    assertEquals(0, new ProcessBuilder("/usr/bin/mkfifo", "-m", "600", pipe).start().waitFor());
    var writer = new ProcessBuilder("/bin/sh", "-c", "printf '%s\\n' \"$1\" > \"$2\"", "sh", TOKEN, pipe).start();
    assertEquals(TOKEN, read(Map.of(), pipe));
    assertEquals(0, writer.waitFor());
  }

  @Test
  void aMistakeNeverRepeatsWhatItRead() throws Exception {
    String almost = TOKEN + "x";
    List<String> files = List.of(file(almost.getBytes(StandardCharsets.UTF_8)), file(new byte[]{(byte) 0xC3, 0x28}),
      file(new byte[5000]), file(new byte[0]), folder.toString(), folder.resolve("missing").toString(), "\0");
    for (String file : files) {
      var failure = assertThrows(RunFailure.class, () -> read(Map.of(), file));
      assertFalse(failure.getMessage().contains(TOKEN), failure.getMessage());
    }
    assertThrows(RunFailure.class, () -> read(Map.of("KEYNEST_TOKEN", almost), null));
    assertTrue(assertThrows(RunFailure.class, () -> read(Map.of(), null)).getMessage().contains("KEYNEST_TOKEN"));
  }

  @Test
  void aFileEveryoneCanReadGivesAWarningOnly() throws Exception {
    String file = file(TOKEN.getBytes(StandardCharsets.UTF_8));
    assumeTrue(Files.getFileStore(folder).supportsFileAttributeView("posix"));
    Files.setPosixFilePermissions(Path.of(file), PosixFilePermissions.fromString("rw-r-----"));
    assertEquals(TOKEN, read(Map.of(), file));
    assertEquals(List.of(), warnings);
    Files.setPosixFilePermissions(Path.of(file), PosixFilePermissions.fromString("r--r--r--"));
    assertEquals(TOKEN, read(Map.of(), file));
    assertEquals(1, warnings.size());
  }
}
