package dev.keynest.manager.state;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class StateDirectoryAppendTest {

  @TempDir
  Path temp;

  private StateDirectory directory;
  private Path logs;

  @BeforeEach
  void open() throws IOException {
    Path state = Files.createDirectory(temp.resolve("state"),
      PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
    directory = StateDirectory.open(new StateDirectoryLocation(state, false));
    logs = directory.subdirectory("logs");
  }

  @AfterEach
  void close() {
    directory.close();
  }

  @Test
  void appendCreatesAnOwnerOnlyFileAndAddsToIt() throws IOException {
    Path file = logs.resolve("a.log");

    assertThat(directory.append(file, 0, new byte[]{1, 2})).isEqualTo(2);
    assertThat(directory.append(file, 2, new byte[]{3})).isEqualTo(3);

    assertThat(Files.readAllBytes(file)).containsExactly(1, 2, 3);
    assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(file))).isEqualTo("rw-------");
  }

  @Test
  void appendRefusesAFileOfAnotherSize() throws IOException {
    Path file = logs.resolve("a.log");
    directory.append(file, 0, new byte[]{1, 2});

    assertThatThrownBy(() -> directory.append(file, 1, new byte[]{3})).isInstanceOf(StateDirectoryException.class)
      .hasMessageContaining("changed unexpectedly");
    assertThatThrownBy(() -> directory.append(logs.resolve("missing.log"), 4, new byte[]{3}))
      .hasMessageContaining("is missing");
    assertThat(Files.readAllBytes(file)).containsExactly(1, 2);
  }

  @Test
  void appendAndTruncateRefuseOpenPermissionsAndLinks() throws IOException {
    Path file = logs.resolve("a.log");
    directory.append(file, 0, new byte[]{1, 2});
    Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r-----"));

    assertThatThrownBy(() -> directory.append(file, 2, new byte[]{3})).hasMessageContaining("group or other");
    assertThatThrownBy(() -> directory.truncate(file, 2, 1)).hasMessageContaining("group or other");

    Path link = Files.createSymbolicLink(logs.resolve("b.log"), file);
    assertThatThrownBy(() -> directory.append(link, 2, new byte[]{3})).hasMessageContaining("not a regular file");
  }

  @Test
  void truncateCutsOnlyAFileOfTheExpectedSize() throws IOException {
    Path file = logs.resolve("a.log");
    directory.append(file, 0, new byte[]{1, 2, 3});

    assertThatThrownBy(() -> directory.truncate(file, 4, 1)).hasMessageContaining("changed unexpectedly");
    assertThat(Files.readAllBytes(file)).containsExactly(1, 2, 3);

    directory.truncate(file, 3, 1);

    assertThat(Files.readAllBytes(file)).containsExactly(1);
    assertThatThrownBy(() -> directory.truncate(file, 1, 5)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> directory.append(directory.path().getParent().resolve("outside.log"), 0, new byte[1]))
      .isInstanceOf(IllegalArgumentException.class);
  }
}
