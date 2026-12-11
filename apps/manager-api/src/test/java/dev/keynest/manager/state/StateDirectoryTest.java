package dev.keynest.manager.state;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class StateDirectoryTest {

  @TempDir
  Path temp;

  @Test
  void aDefaultLocationIsCreatedOwnerOnlyWithItsParents() throws IOException {
    Path state = temp.resolve("home/.keynest/state");

    try (StateDirectory directory = StateDirectory.open(new StateDirectoryLocation(state, true))) {
      assertThat(directory.path()).isEqualTo(state.toRealPath());
      assertThat(directory.temporary()).isFalse();
      assertThat(mode(state)).isEqualTo("rwx------");
      assertThat(mode(state.getParent())).isEqualTo("rwx------");
      assertThat(Files.exists(state.resolve(StateDirectory.LOCK_FILE))).isTrue();
      assertThat(mode(state.resolve(StateDirectory.LOCK_FILE))).isEqualTo("rw-------");
    }
    assertThat(Files.isDirectory(state)).as("a persistent directory stays after close").isTrue();
  }

  @Test
  void aConfiguredLocationMustAlreadyExist() {
    Path state = temp.resolve("missing");

    assertThatThrownBy(() -> StateDirectory.open(new StateDirectoryLocation(state, false)))
      .isInstanceOf(StateDirectoryException.class).hasMessageContaining("does not exist");
    assertThat(Files.exists(state)).isFalse();
  }

  @Test
  void refusesASymbolicLinkAndAFile() throws IOException {
    Path real = ownerOnlyDirectory("real");
    Path link = Files.createSymbolicLink(temp.resolve("link"), real);
    Path file = Files.createFile(temp.resolve("file"));

    assertThatThrownBy(() -> StateDirectory.open(new StateDirectoryLocation(link, false)))
      .hasMessageContaining("symbolic link");
    assertThatThrownBy(() -> StateDirectory.open(new StateDirectoryLocation(file, false)))
      .hasMessageContaining("not a directory");
  }

  @Test
  void refusesGroupOrOtherPermissions() throws IOException {
    for (String mode : List.of("rwxr-x---", "rwx---r--", "rwx-----x", "rwx-w----")) {
      Path state = Files.createDirectory(temp.resolve("loose-" + mode.replace('-', '_')));
      Files.setPosixFilePermissions(state, PosixFilePermissions.fromString(mode));

      assertThatThrownBy(() -> StateDirectory.open(new StateDirectoryLocation(state, false)))
        .isInstanceOf(StateDirectoryException.class).hasMessageContaining("group or other permissions");
      assertThat(Files.exists(state.resolve(StateDirectory.LOCK_FILE))).isFalse();
    }
  }

  @Test
  void refusesADirectoryThisUserCannotWrite() throws IOException {
    Path state = ownerOnlyDirectory("read-only");
    Files.setPosixFilePermissions(state, PosixFilePermissions.fromString("r-x------"));
    try {
      if (Files.isWritable(state))
        return; // Running as root: permissions do not stop writes, so this check cannot be observed.
      assertThatThrownBy(() -> StateDirectory.open(new StateDirectoryLocation(state, false)))
        .isInstanceOf(StateDirectoryException.class).hasMessageContaining("cannot write");
    } finally {
      Files.setPosixFilePermissions(state, PosixFilePermissions.fromString("rwx------"));
    }
  }

  @Test
  void aSecondOpenInThisProcessIsRefusedUntilTheFirstCloses() throws IOException {
    Path state = ownerOnlyDirectory("locked");
    StateDirectory first = StateDirectory.open(new StateDirectoryLocation(state, false));

    assertThatThrownBy(() -> StateDirectory.open(new StateDirectoryLocation(state, false)))
      .isInstanceOf(StateDirectoryException.class).hasMessageContaining("another Keynest instance holds its lock");

    first.close();
    first.close();
    try (StateDirectory again = StateDirectory.open(new StateDirectoryLocation(state, false))) {
      assertThat(again.path()).isEqualTo(state.toRealPath());
    }
  }

  @Test
  void anotherProcessHoldingTheLockRefusesStartup() throws Exception {
    Path state = ownerOnlyDirectory("other-process");
    String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
    Process holder = new ProcessBuilder(java, "-cp", System.getProperty("java.class.path"),
      StateDirectoryLockHolder.class.getName(), state.toString()).redirectErrorStream(true).start();
    try {
      var output = new BufferedReader(new InputStreamReader(holder.getInputStream(), StandardCharsets.UTF_8));
      String line;
      do {
        line = output.readLine();
      } while (line != null && !line.equals("locked"));
      assertThat(line).as("the child JVM took the lock").isEqualTo("locked");

      assertThatThrownBy(() -> StateDirectory.open(new StateDirectoryLocation(state, false)))
        .isInstanceOf(StateDirectoryException.class).hasMessageContaining("another Keynest instance holds its lock");
    } finally {
      holder.getOutputStream().close();
      if (!holder.waitFor(30, TimeUnit.SECONDS))
        holder.destroyForcibly();
    }
    try (StateDirectory directory = StateDirectory.open(new StateDirectoryLocation(state, false))) {
      assertThat(directory.path()).isEqualTo(state.toRealPath());
    }
  }

  @Test
  void aRefusedSecondOpenInThisProcessKeepsTheFirstOnesLock() throws Exception {
    Path state = ownerOnlyDirectory("kept-lock");
    try (StateDirectory first = StateDirectory.open(new StateDirectoryLocation(state, false))) {
      assertThatThrownBy(() -> StateDirectory.open(new StateDirectoryLocation(state, false)))
        .hasMessageContaining("another Keynest instance holds its lock");

      assertThat(probeLockInAnotherProcess(state)).as("the operating system lock is still held").isEqualTo("refused");
    }
    assertThat(probeLockInAnotherProcess(state)).isEqualTo("acquired");
  }

  @Test
  void refusesADirectoryOwnedByAnotherUser() throws IOException {
    Assumptions.assumeTrue("root".equals(System.getProperty("user.name")),
      "only root can create a writable directory owned by another user");
    Path state = ownerOnlyDirectory("other-owner");
    Files.setAttribute(state, "unix:uid", 4242);

    assertThatThrownBy(() -> StateDirectory.open(new StateDirectoryLocation(state, false)))
      .isInstanceOf(StateDirectoryException.class).hasMessageContaining("not owned by the API's user");
    try (Stream<Path> entries = Files.list(state)) {
      assertThat(entries).as("no probe or lock file is left").isEmpty();
    }
  }

  @Test
  void leftoversOfAnInterruptedWriteAreRemoved() throws IOException {
    Path state = ownerOnlyDirectory("leftovers");
    Path keyring = Files.createDirectory(state.resolve("keyring"));
    Files.setPosixFilePermissions(keyring, PosixFilePermissions.fromString("rwx------"));
    Path rootLeftover = Files.createFile(state.resolve(".owner-probe-1.part"));
    Path keyringLeftover = Files.createFile(keyring.resolve(".keyring.v1-2.part"));
    Path kept = Files.createFile(keyring.resolve("notes.part"));

    try (StateDirectory directory = StateDirectory.open(new StateDirectoryLocation(state, false))) {
      assertThat(Files.exists(rootLeftover)).isFalse();
      assertThat(Files.exists(keyringLeftover)).as("removed only when the subdirectory is used").isTrue();
      directory.subdirectory("keyring");
      assertThat(Files.exists(keyringLeftover)).isFalse();
      assertThat(Files.exists(kept)).as("only hidden temporary files are removed").isTrue();
    }
  }

  @Test
  void readsRefuseADirectoryOrAPipeAtTheFilePath() throws Exception {
    Path state = ownerOnlyDirectory("special-files");
    try (StateDirectory directory = StateDirectory.open(new StateDirectoryLocation(state, false))) {
      Path keyring = directory.subdirectory("keyring");
      Path asDirectory = Files.createDirectory(keyring.resolve("keyring.v1"));
      Files.setPosixFilePermissions(asDirectory, PosixFilePermissions.fromString("rwx------"));
      assertThatThrownBy(() -> directory.read(asDirectory, 10)).hasMessageContaining("not a regular file");

      Path pipe = keyring.resolve("pipe");
      Process mkfifo;
      try {
        mkfifo = new ProcessBuilder("mkfifo", "-m", "600", pipe.toString()).start();
      } catch (IOException e) {
        return; // No mkfifo on this system.
      }
      if (mkfifo.waitFor(30, TimeUnit.SECONDS) && mkfifo.exitValue() == 0)
        assertThatThrownBy(() -> directory.read(pipe, 10)).hasMessageContaining("not a regular file");
    }
  }

  @Test
  void aTemporaryDirectoryIsOwnerOnlyAndRemovedOnClose() throws IOException {
    StateDirectory directory = StateDirectory.open(new StateDirectoryLocation(null, true));
    Path path = directory.path();
    assertThat(directory.temporary()).isTrue();
    assertThat(mode(path)).isEqualTo("rwx------");
    directory.writeAtomically(directory.subdirectory("keyring").resolve("file"), new byte[]{1, 2, 3});

    directory.close();

    assertThat(Files.exists(path)).isFalse();
  }

  @Test
  void subdirectoriesAreCreatedOwnerOnlyAndCheckedWhenTheyExist() throws IOException {
    Path state = ownerOnlyDirectory("subdirectories");
    try (StateDirectory directory = StateDirectory.open(new StateDirectoryLocation(state, false))) {
      Path keyring = directory.subdirectory("keyring");
      assertThat(keyring).isEqualTo(directory.path().resolve("keyring"));
      assertThat(mode(keyring)).isEqualTo("rwx------");
      assertThat(directory.subdirectory("keyring")).isEqualTo(keyring);

      Files.setPosixFilePermissions(keyring, PosixFilePermissions.fromString("rwxr-x---"));
      assertThatThrownBy(() -> directory.subdirectory("keyring")).hasMessageContaining("group or other permissions");

      Files.createFile(directory.path().resolve("plain"));
      assertThatThrownBy(() -> directory.subdirectory("plain")).hasMessageContaining("not a directory");
      Files.createSymbolicLink(directory.path().resolve("linked"), temp);
      assertThatThrownBy(() -> directory.subdirectory("linked")).hasMessageContaining("not a directory");

      for (String bad : List.of("..", "../escape", "a/b", "", "Upper", ".hidden"))
        assertThatThrownBy(() -> directory.subdirectory(bad)).isInstanceOf(IllegalArgumentException.class);
    }
  }

  @Test
  void atomicWritesAreOwnerOnlyReplaceTheTargetAndLeaveNoTemporaryFile() throws IOException {
    Path state = ownerOnlyDirectory("writes");
    try (StateDirectory directory = StateDirectory.open(new StateDirectoryLocation(state, false))) {
      Path file = directory.subdirectory("keyring").resolve("keyring.v1");

      directory.writeAtomically(file, "first".getBytes(StandardCharsets.UTF_8));
      assertThat(mode(file)).isEqualTo("rw-------");
      directory.writeAtomically(file, "second".getBytes(StandardCharsets.UTF_8));

      assertThat(directory.read(file, 100)).asString(StandardCharsets.UTF_8).isEqualTo("second");
      assertThat(mode(file)).isEqualTo("rw-------");
      try (Stream<Path> entries = Files.list(file.getParent())) {
        assertThat(entries).containsExactly(file);
      }
    }
  }

  @Test
  void aFailedWriteKeepsTheOldFile() throws IOException {
    Path state = ownerOnlyDirectory("failed-write");
    try (StateDirectory directory = StateDirectory.open(new StateDirectoryLocation(state, false))) {
      Path keyring = directory.subdirectory("keyring");
      Path file = keyring.resolve("keyring.v1");
      directory.writeAtomically(file, new byte[]{1});
      Files.setPosixFilePermissions(keyring, PosixFilePermissions.fromString("r-x------"));
      try {
        if (Files.isWritable(keyring))
          return; // Running as root.
        assertThatThrownBy(() -> directory.writeAtomically(file, new byte[]{2}))
          .isInstanceOf(StateDirectoryException.class).hasMessageContaining("cannot be written");
      } finally {
        Files.setPosixFilePermissions(keyring, PosixFilePermissions.fromString("rwx------"));
      }
      assertThat(directory.read(file, 10)).containsExactly(1);
    }
  }

  @Test
  void readsRefuseLooseLinkedLargeOrOutsideFiles() throws IOException {
    Path state = ownerOnlyDirectory("reads");
    try (StateDirectory directory = StateDirectory.open(new StateDirectoryLocation(state, false))) {
      Path keyring = directory.subdirectory("keyring");
      assertThat(directory.read(keyring.resolve("missing"), 10)).isNull();

      Path loose = keyring.resolve("loose");
      directory.writeAtomically(loose, new byte[]{1});
      Files.setPosixFilePermissions(loose, PosixFilePermissions.fromString("rw-r-----"));
      assertThatThrownBy(() -> directory.read(loose, 10)).hasMessageContaining("group or other permissions");

      Path large = keyring.resolve("large");
      directory.writeAtomically(large, new byte[11]);
      assertThatThrownBy(() -> directory.read(large, 10)).hasMessageContaining("too large");
      assertThat(directory.read(large, 11)).hasSize(11);

      Path target = Files.writeString(temp.resolve("outside"), "x");
      Files.setPosixFilePermissions(target, PosixFilePermissions.fromString("rw-------"));
      Path link = Files.createSymbolicLink(keyring.resolve("link"), target);
      assertThatThrownBy(() -> directory.read(link, 10)).hasMessageContaining("not a regular file");

      assertThatThrownBy(() -> directory.read(target, 10)).isInstanceOf(IllegalArgumentException.class);
      assertThatThrownBy(() -> directory.writeAtomically(target, new byte[1]))
        .isInstanceOf(IllegalArgumentException.class);
      assertThatThrownBy(() -> directory.read(keyring.resolve("../../escape"), 10))
        .isInstanceOf(IllegalArgumentException.class);
    }
  }

  @Test
  void aClosedDirectoryRefusesUse() throws IOException {
    Path state = ownerOnlyDirectory("closed");
    StateDirectory directory = StateDirectory.open(new StateDirectoryLocation(state, false));
    directory.close();

    assertThatThrownBy(() -> directory.subdirectory("keyring")).isInstanceOf(IllegalStateException.class);
  }

  @Test
  void nestedSubdirectoriesAreOwnerOnlyAndStayInside() throws IOException {
    Path state = ownerOnlyDirectory("nested");
    try (StateDirectory directory = StateDirectory.open(new StateDirectoryLocation(state, false))) {
      Path keyring = directory.subdirectory("keyring");
      Path codes = directory.subdirectory(keyring, "codes");

      assertThat(codes).isEqualTo(keyring.resolve("codes"));
      assertThat(mode(codes)).isEqualTo("rwx------");
      assertThat(directory.subdirectory(keyring, "codes")).isEqualTo(codes);
      assertThat(directory.subdirectory(directory.path(), "keyring")).isEqualTo(keyring);
      assertThatThrownBy(() -> directory.subdirectory(temp, "codes")).isInstanceOf(IllegalArgumentException.class);
      assertThatThrownBy(() -> directory.subdirectory(keyring, "..")).isInstanceOf(IllegalArgumentException.class);
      Files.setPosixFilePermissions(codes, PosixFilePermissions.fromString("rwxrwx---"));
      assertThatThrownBy(() -> directory.subdirectory(keyring, "codes"))
        .hasMessageContaining("group or other permissions");
    }
  }

  @Test
  void filesAreListedWithoutLeftoversAndDeletedWithoutTouchingDirectories() throws IOException {
    Path state = ownerOnlyDirectory("listing");
    try (StateDirectory directory = StateDirectory.open(new StateDirectoryLocation(state, false))) {
      Path keyring = directory.subdirectory("keyring");
      directory.writeAtomically(keyring.resolve("b.code"), new byte[]{1});
      directory.writeAtomically(keyring.resolve("a.code"), new byte[]{2});
      directory.subdirectory(keyring, "codes");
      Files.createFile(keyring.resolve(".a.code.part"));
      Files.createSymbolicLink(keyring.resolve("link.code"), temp);

      assertThat(directory.fileNames(keyring)).containsExactly("a.code", "b.code");

      directory.delete(keyring.resolve("a.code"));
      directory.delete(keyring.resolve("missing.code"));
      assertThat(directory.fileNames(keyring)).containsExactly("b.code");
      assertThatThrownBy(() -> directory.delete(keyring.resolve("codes"))).isInstanceOf(IllegalArgumentException.class);
      assertThat(Files.isDirectory(keyring.resolve("codes"))).isTrue();
      assertThatThrownBy(() -> directory.delete(temp.resolve("outside"))).isInstanceOf(IllegalArgumentException.class);
      assertThatThrownBy(() -> directory.fileNames(temp)).isInstanceOf(IllegalArgumentException.class);
    }
  }

  private static String probeLockInAnotherProcess(Path state) throws Exception {
    String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
    Process probe = new ProcessBuilder(java, "-cp", System.getProperty("java.class.path"),
      StateDirectoryLockHolder.class.getName(), state.toString(), "probe").redirectErrorStream(true).start();
    String result;
    try (var output = new BufferedReader(new InputStreamReader(probe.getInputStream(), StandardCharsets.UTF_8))) {
      do {
        result = output.readLine();
      } while (result != null && !result.equals("acquired") && !result.equals("refused"));
    }
    if (!probe.waitFor(30, TimeUnit.SECONDS))
      probe.destroyForcibly();
    return result;
  }

  private Path ownerOnlyDirectory(String name) throws IOException {
    Path path = Files.createDirectory(temp.resolve(name));
    Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwx------"));
    return path;
  }

  private static String mode(Path path) throws IOException {
    return PosixFilePermissions.toString(Files.getPosixFilePermissions(path));
  }
}
