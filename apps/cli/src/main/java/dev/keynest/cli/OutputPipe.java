package dev.keynest.cli;

import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.Pipe;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * A pipe of our own for a command's output, on Linux. Java's own closes as soon as the command ends and loses what a
 * program such as {@code tee} still writes, unless it is being read at that moment.
 */
record OutputPipe(Pipe pipe, Path open) {
  private static final Path OPEN_FILES = Path.of("/proc/self/fd");

  /** A new pipe, or null where the system has no path for one. */
  static OutputPipe create() {
    Pipe pipe = null;
    try {
      if (!Files.isDirectory(OPEN_FILES))
        return null;
      List<String> before = names();
      pipe = Pipe.open();
      for (Path file : files()) {
        String name = nameOf(file);
        // Each pipe has a number of its own, which its two ends share. The path of either opens the end to write to.
        if (name.startsWith("pipe:") && !before.contains(name)) {
          // Refused here, and not when the command starts.
          new FileOutputStream(file.toFile()).close();
          return new OutputPipe(pipe, file);
        }
      }
    } catch (IOException | SecurityException | UnsupportedOperationException notHere) {
      // Java's own pipe does, nearly always.
    }
    close(pipe);
    return null;
  }

  ProcessBuilder.Redirect forCommand() {
    return ProcessBuilder.Redirect.to(open.toFile());
  }

  /** What the command writes, after the command has its end, so that the output ends when the last writer does. */
  InputStream reading() throws IOException {
    pipe.sink().close();
    return Channels.newInputStream(pipe.source());
  }

  void close() {
    close(pipe);
  }

  /** Whether this is the system's message, in its own language, for writing where nobody reads any more. */
  static boolean nobodyReads(IOException failure) {
    Pipe pipe = null;
    try {
      pipe = Pipe.open();
      pipe.source().close();
      pipe.sink().write(ByteBuffer.allocate(1));
      return false;
    } catch (IOException known) {
      return String.valueOf(known.getMessage()).equals(failure.getMessage());
    } finally {
      close(pipe);
    }
  }

  private static void close(Pipe pipe) {
    if (pipe == null)
      return;
    try (var source = pipe.source(); var sink = pipe.sink()) {
      // Both are closed here.
    } catch (IOException over) {
      // They are closed either way.
    }
  }

  private static List<String> names() throws IOException {
    List<String> names = new ArrayList<>();
    for (Path file : files())
      names.add(nameOf(file));
    return names;
  }

  private static List<Path> files() throws IOException {
    List<Path> files = new ArrayList<>();
    try (DirectoryStream<Path> open = Files.newDirectoryStream(OPEN_FILES)) {
      open.forEach(files::add);
    }
    return files;
  }

  private static String nameOf(Path file) {
    try {
      return Files.readSymbolicLink(file).toString();
    } catch (IOException closedMeanwhile) {
      return "";
    }
  }
}
