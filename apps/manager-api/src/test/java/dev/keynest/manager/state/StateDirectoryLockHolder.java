package dev.keynest.manager.state;

import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/** Run in a child JVM: holds the state directory lock until its standard input closes. */
final class StateDirectoryLockHolder {

  private StateDirectoryLockHolder() {
  }

  public static void main(String[] args) throws Exception {
    try (
      FileChannel channel = FileChannel.open(Path.of(args[0], StateDirectory.LOCK_FILE), StandardOpenOption.CREATE,
        StandardOpenOption.WRITE);
      FileLock lock = channel.lock()) {
      System.out.println("locked");
      System.out.flush();
      while (System.in.read() >= 0) {
        // Wait for the parent to close the pipe.
      }
    }
  }
}
