package dev.keynest.cli;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** ADR-0047 §6: what another account of this computer could change is refused, wherever on the way to it that is. */
class FileRightsTest {
  @TempDir
  Path temporary;
  private Path folder;
  private Path file;

  @BeforeEach
  void files() throws IOException {
    folder = Files.createDirectory(temporary.toRealPath().resolve("tasks"));
    file = Files.writeString(folder.resolve("deploy.txt"), "x");
  }

  private static void check(Path path, boolean alone) throws RunFailure {
    FileRights.of(Host.current()).check(path, "the file", alone);
  }

  private static void mode(Path path, String mode) throws IOException {
    Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(mode));
  }

  private void refused(Path path, boolean alone, String why) {
    var failure = assertThrows(RunFailure.class, () -> check(path, alone), why);
    assertTrue(failure.getMessage().contains("can change the file"), failure.getMessage());
  }

  @Test
  void aFileInAFolderOfOnesOwnIsFine() throws Exception {
    if (!HelperTest.WINDOWS) {
      mode(folder, "rwx------");
      mode(file, "rw-r--r--");
    }
    assertDoesNotThrow(() -> check(file, true));
    assertDoesNotThrow(() -> check(folder, false));
  }

  @Test
  void onLinuxAndMacWritingByOthersIsRefusedAlsoAbove() throws Exception {
    assumeFalse(HelperTest.WINDOWS);
    mode(folder, "rwxr-xr-x");
    for (String open : new String[]{"rw-rw-r--", "rw-r--rw-"}) {
      mode(file, open);
      // On macOS these groups are administrators.
      if (open.startsWith("rw-rw") && System.getProperty("os.name").startsWith("Mac")
        && List.of(0, 80).contains(Files.getAttribute(file, "unix:gid")))
        continue;
      refused(file, false, open);
    }
    mode(file, "rw-r--r--");
    mode(folder, "rwxr-xrwx");
    refused(file, false, "the folder");
    refused(folder, false, "the folder itself");
    mode(folder, "rwxr-xr-x");
    Path below = Files.createDirectory(folder.resolve("below"));
    Path deep = Files.writeString(below.resolve("deep.txt"), "x");
    assertDoesNotThrow(() -> check(deep, true));
    mode(folder, "rwxr-xrwx");
    refused(deep, false, "a folder above the folder");
  }

  /** As /tmp: others can put files there, and not replace ours. */
  @Test
  void aFolderWhereOnlyOwnersRemoveTheirFilesIsFineAboveAndNotItself() throws Exception {
    assumeFalse(HelperTest.WINDOWS);
    mode(file, "rw-r--r--");
    Files.setAttribute(folder, "unix:mode", 01777);
    assertDoesNotThrow(() -> check(file, false));
    refused(file, true, "others can put something beside a program");
    refused(folder, false, "others can put something where the command runs");
  }

  @Test
  void aLinkIsFollowedAndEveryPlaceOnItsWayCounts() throws Exception {
    assumeFalse(HelperTest.WINDOWS);
    mode(file, "rw-r--r--");
    mode(folder, "rwxr-xr-x");
    Path open = Files.createDirectory(temporary.toRealPath().resolve("open"));
    Path middle = Files.createSymbolicLink(open.resolve("middle"), file);
    Path link = Files.createSymbolicLink(folder.resolve("link"), middle);
    mode(open, "rwxr-xr-x");
    assertDoesNotThrow(() -> check(link, false));
    mode(open, "rwxr-xrwx");
    refused(link, false, "someone could point the link in the middle elsewhere");
    mode(open, "rwxr-xr-x");
    mode(file, "rw-r--rw-");
    refused(link, false, "what it leads to");
  }

  /** Root may give files away, so this runs where the tests are root's, as in many containers. */
  @Test
  void aLinkOfAnotherAccountIsRefused() throws Exception {
    assumeFalse(HelperTest.WINDOWS);
    mode(file, "rw-r--r--");
    Files.setAttribute(folder, "unix:mode", 01777);
    Path link = Files.createSymbolicLink(folder.resolve("link"), file);
    assumeTrue((int) Files.getAttribute(link, "unix:uid", java.nio.file.LinkOption.NOFOLLOW_LINKS) == 0);
    assertDoesNotThrow(() -> check(link, false));
    Files.setAttribute(link, "unix:uid", 12345, java.nio.file.LinkOption.NOFOLLOW_LINKS);
    refused(link, false, "its owner can point it elsewhere");
  }

  @Test
  void onWindowsARightForEveryoneIsRefused() throws Exception {
    assumeTrue(HelperTest.WINDOWS);
    var everyone = Files.getFileAttributeView(Path.of(System.getenv("PUBLIC")), AclFileAttributeView.class).getAcl()
      .stream().map(AclEntry::principal).filter(one -> one.getName().endsWith("INTERACTIVE")).findFirst();
    assumeTrue(everyone.isPresent());
    for (AclEntryPermission permission : new AclEntryPermission[]{AclEntryPermission.WRITE_DATA,
      AclEntryPermission.WRITE_ACL, AclEntryPermission.DELETE})
      for (Path place : new Path[]{file, folder}) {
        var view = Files.getFileAttributeView(place, AclFileAttributeView.class);
        var before = view.getAcl();
        var acl = new ArrayList<>(before);
        acl.add(AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(everyone.orElseThrow())
          .setPermissions(permission, AclEntryPermission.READ_ATTRIBUTES).build());
        view.setAcl(acl);
        refused(file, true, permission + " on " + place);
        view.setAcl(before);
      }
    assertDoesNotThrow(() -> check(file, true));
  }

  @Test
  void whatIsNotThereIsRefused() {
    assertThrows(RunFailure.class, () -> check(folder.resolve("gone"), false));
  }

  /** Some programs, such as Python for its temporary folders, give the rights to "the owner" and not to an account. */
  @Test
  void onWindowsARightOfTheOwnerIsTheOwners() throws Exception {
    assumeTrue(HelperTest.WINDOWS);
    for (Path place : new Path[]{file, folder})
      grant(place, "*S-1-3-4:F");
    assertDoesNotThrow(() -> check(file, true));
    grant(file, "*S-1-5-4:W");
    refused(file, true, "INTERACTIVE");
  }

  private static void grant(Path place, String right) throws Exception {
    Process icacls = new ProcessBuilder("icacls", place.toString(), "/grant", right).redirectErrorStream(true).start();
    icacls.getInputStream().readAllBytes();
    assertEquals(0, icacls.waitFor());
  }
}
