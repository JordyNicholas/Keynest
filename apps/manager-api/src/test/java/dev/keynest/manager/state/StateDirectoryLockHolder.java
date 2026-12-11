package dev.keynest.manager.state;

import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * Run in a child JVM. With one argument it holds the state directory lock until its standard input closes; with
 * {@code probe} as the second argument it tries the lock once and prints {@code acquired} or {@code refused}.
 */
final class StateDirectoryLockHolder {

  private StateDirectoryLockHolder() {
  }

  public static void main(String[] args) throws Exception {
    if (args.length > 1 && args[1].equals("probe")) {
      try (
        FileChannel channel = FileChannel.open(Path.of(args[0], StateDirectory.LOCK_FILE), StandardOpenOption.CREATE,
          StandardOpenOption.WRITE);
        FileLock lock = channel.tryLock()) {
        System.out.println(lock == null ? "refused" : "acquired");
      }
      return;
    }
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
