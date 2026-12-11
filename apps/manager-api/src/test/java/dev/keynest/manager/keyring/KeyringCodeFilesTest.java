package dev.keynest.manager.keyring;

import dev.keynest.manager.state.StateDirectory;
import dev.keynest.manager.state.StateDirectoryLocation;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;

import static org.assertj.core.api.Assertions.assertThat;

class KeyringCodeFilesTest {

  private static final byte[] EPOCH = new byte[16];
  private static final byte[] OTHER_EPOCH = new byte[16];
  private static final String CODE = "ABCDEFGHIJKLMN23";

  static {
    OTHER_EPOCH[0] = 1;
  }

  @TempDir
  Path temp;
  private StateDirectory directory;
  private KeyringCodeFiles codes;

  @BeforeEach
  void open() throws IOException {
    Path state = Files.createDirectory(temp.resolve("state"));
    Files.setPosixFilePermissions(state, PosixFilePermissions.fromString("rwx------"));
    directory = StateDirectory.open(new StateDirectoryLocation(state, false));
    codes = new KeyringCodeFiles(directory);
  }

  @AfterEach
  void close() {
    directory.close();
  }

  @Test
  void aCodeFileIsOwnerOnlyInAnOwnerOnlyDirectoryAndRecordsItsInputs() throws IOException {
    Path file = codes.issue(KeyringCodes.Action.ROTATE, KeyringCodes.ALL, EPOCH, 7, CODE);

    assertThat(file).isEqualTo(directory.path().resolve("keyring/codes/rotate.code"));
    assertThat(mode(file)).isEqualTo("rw-------");
    assertThat(mode(file.getParent())).isEqualTo("rwx------");
    assertThat(mode(file.getParent().getParent())).isEqualTo("rwx------");
    assertThat(Files.readString(file)).startsWith("# Keynest keyring one-time code.").contains("\ncode=" + CODE + "\n",
      "\naction=rotate\n", "\nscope=all\n", "\nepoch=00000000000000000000000000000000\n", "\ncounter=7\n");
  }

  @Test
  void aSecondRequestReplacesTheFileAndUseDeletesIt() throws IOException {
    codes.issue(KeyringCodes.Action.BACKUP_CONFIRMED, KeyringCodes.ALL, EPOCH, 1, CODE);
    Path file = codes.issue(KeyringCodes.Action.BACKUP_CONFIRMED, KeyringCodes.ALL, EPOCH, 1, "ZZZZZZZZZZZZZZZZ");

    assertThat(Files.readString(file)).contains("code=ZZZZZZZZZZZZZZZZ").doesNotContain(CODE);
    assertThat(directory.fileNames(file.getParent())).containsExactly("backup-confirmed.code");

    codes.remove(KeyringCodes.Action.BACKUP_CONFIRMED);
    assertThat(file).doesNotExist();
    codes.remove(KeyringCodes.Action.BACKUP_CONFIRMED);
  }

  @Test
  void filesForAnotherEpochOrCounterOrUnreadableOnesAreStale() throws IOException {
    codes.issue(KeyringCodes.Action.ROTATE, KeyringCodes.ALL, EPOCH, 3, CODE);
    codes.issue(KeyringCodes.Action.ROTATE_UNBACKED, KeyringCodes.ALL, EPOCH, 2, CODE);
    codes.issue(KeyringCodes.Action.BACKUP_CONFIRMED, KeyringCodes.ALL, OTHER_EPOCH, 3, CODE);
    Path folder = codes.file(KeyringCodes.Action.ROTATE).getParent();
    directory.writeAtomically(folder.resolve("garbage.code"), new byte[]{(byte) 0xff, 0x0a});
    directory.writeAtomically(folder.resolve("duplicate.code"),
      "epoch=00000000000000000000000000000000\ncounter=3\ncounter=3\n".getBytes(StandardCharsets.UTF_8));
    directory.writeAtomically(folder.resolve("notes.txt"), new byte[]{1});

    assertThat(codes.removeStale(EPOCH, 3)).isEqualTo(4);

    assertThat(directory.fileNames(folder)).containsExactly("notes.txt", "rotate.code");
    assertThat(codes.removeStale(EPOCH, 3)).isZero();
    assertThat(codes.removeStale(EPOCH, 4)).isEqualTo(1);
    assertThat(directory.fileNames(folder)).containsExactly("notes.txt");
  }

  @Test
  void aCodeFileThatOthersCanReadIsStale() throws IOException {
    Path file = codes.issue(KeyringCodes.Action.ROTATE, KeyringCodes.ALL, EPOCH, 0, CODE);
    Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r--r--"));

    assertThat(codes.removeStale(EPOCH, 0)).isEqualTo(1);
    assertThat(file).doesNotExist();
  }

  private static String mode(Path path) throws IOException {
    return PosixFilePermissions.toString(Files.getPosixFilePermissions(path));
  }
}
