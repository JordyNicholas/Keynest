package dev.keynest.cli;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;

/** What a task's files hold right now (ADR-0047 §2): the SHA-256 of its program and of each watched file. */
record Fingerprints(String program, Map<String, String> watched) {
  /** All watched files of a task together. */
  private static final long MAX_WATCHED_BYTES = 10 * 1024 * 1024;

  static Fingerprints of(TaskFile.Task task) throws RunFailure {
    String program = of(Path.of(task.program()), "its program", task, Long.MAX_VALUE).hash();
    Map<String, String> watched = new LinkedHashMap<>();
    long left = MAX_WATCHED_BYTES;
    for (String file : task.watch()) {
      Read read = of(task.watched(file), "the watched file " + file, task, left);
      left -= read.bytes();
      watched.put(file, read.hash());
    }
    return new Fingerprints(program, watched);
  }

  private record Read(String hash, long bytes) {
  }

  private static Read of(Path file, String what, TaskFile.Task task, long most) throws RunFailure {
    try {
      if (!Files.exists(file))
        throw new RunFailure("task " + task.name() + " can't run: " + what + " isn't there");
      // A device or a pipe could give something else each time, or never end.
      if (!Files.isRegularFile(file))
        throw new RunFailure("task " + task.name() + " can't run: " + what + " isn't an ordinary file");
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      long bytes = 0;
      try (InputStream in = Files.newInputStream(file)) {
        byte[] buffer = new byte[64 * 1024];
        for (int length; (length = in.read(buffer)) >= 0;) {
          digest.update(buffer, 0, length);
          bytes += length;
          if (bytes > most)
            throw new RunFailure(
              "task " + task.name() + " can't run: its watched files have more than 10 MiB together");
        }
      }
      return new Read(HexFormat.of().formatHex(digest.digest()), bytes);
    } catch (IOException | SecurityException unreadable) {
      throw new RunFailure("task " + task.name() + " can't run: " + what + " can't be read");
    } catch (GeneralSecurityException impossible) {
      throw new IllegalStateException(impossible);
    }
  }
}
