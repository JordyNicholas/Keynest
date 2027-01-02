package dev.keynest.cli;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/** Starts the command, waits for it and returns its exit code (ADR-0043 §7). */
final class Runner {
  /** Told just before the command starts, and as soon as it runs. */
  interface Watcher {
    void starting();

    void started(Process process);
  }

  /**
   * Where a command runs and what it gets besides its secrets.
   *
   * @param folder    {@code null} for the folder {@code keynest} was started in
   * @param input     whether it gets the input of {@code keynest}; otherwise it has none
   * @param variables set after everything else
   */
  record Place(Path folder, boolean input, Map<String, String> variables) {
    static final Place HERE = new Place(null, true, Map.of());
  }

  /** How long to wait for output after the command ended, when something it left running keeps it open. */
  private static final long LEFTOVER_NANOS = 2_000_000_000L;
  /** The most a pipe holds: 1 MiB on Linux, and less by default and elsewhere. */
  private static final long UNDER_WAY_BYTES = 1024 * 1024;

  private final Host host;
  private final OutputStream out;
  private final OutputStream err;
  private final Watcher watcher;
  private final Consumer<String> messages;

  Runner(Host host, OutputStream out, OutputStream err, Watcher watcher, Consumer<String> messages) {
    this.host = host;
    this.out = out;
    this.err = err;
    this.watcher = watcher;
    this.messages = messages;
  }

  int run(List<String> command, List<Secret> secrets, boolean masking) throws RunFailure {
    return run(command, secrets, masking, Place.HERE);
  }

  int run(List<String> command, List<Secret> secrets, boolean masking, Place place) throws RunFailure {
    var builder = new ProcessBuilder(CommandLine.of(command, host));
    ChildEnvironment.prepare(builder.environment(), secrets, host, messages);
    builder.environment().putAll(place.variables());
    if (place.folder() != null)
      builder.directory(place.folder().toFile());
    if (place.input())
      builder.redirectInput(ProcessBuilder.Redirect.INHERIT);
    if (!masking)
      builder.redirectOutput(ProcessBuilder.Redirect.INHERIT).redirectError(ProcessBuilder.Redirect.INHERIT);
    watcher.starting();
    // Already waiting when the command starts, see Copying.copy.
    var stdout = new Copying(new Masking(secrets, host.encoding(), out));
    var stderr = new Copying(new Masking(secrets, host.encoding(), err));
    OutputPipe outPipe = masking ? OutputPipe.create() : null;
    OutputPipe errPipe = masking ? OutputPipe.create() : null;
    if (outPipe != null)
      builder.redirectOutput(outPipe.forCommand());
    if (errPipe != null)
      builder.redirectError(errPipe.forCommand());
    if (masking) {
      stdout.start();
      stderr.start();
    }
    Process process;
    try {
      process = builder.start();
      watcher.started(process);
      stdout.from = outPipe == null ? process.getInputStream() : outPipe.reading();
      stderr.from = errPipe == null ? process.getErrorStream() : errPipe.reading();
    } catch (IOException | IllegalArgumentException refused) {
      stdout.interrupt();
      stderr.interrupt();
      if (outPipe != null)
        outPipe.close();
      if (errPipe != null)
        errPipe.close();
      throw CommandLine.notStarted(command, host);
    }
    if (!place.input())
      try {
        process.getOutputStream().close();
      } catch (IOException over) {
        // It reads nothing either way.
      }
    if (!masking)
      return finished(process);
    int code = finished(process);
    stdout.commandEnded();
    stderr.commandEnded();
    stdout.end();
    stderr.end();
    if (stdout.failed || stderr.failed) {
      messages.accept("the command's output couldn't be written");
      return code == 0 ? RunFailure.FAILED : code;
    }
    return code;
  }

  private static int finished(Process process) {
    while (true)
      try {
        return process.waitFor();
      } catch (InterruptedException ignored) {
        // Nothing here interrupts; the command's end is what counts.
      }
  }

  /** One of the command's two outputs, on its way to ours. */
  private final class Copying extends Thread {
    private final Masking to;
    private volatile InputStream from;
    private volatile boolean failed;
    private long read;
    private long waited;
    private long waitingSince;
    private boolean waiting;
    private long readAtEnd;
    private long waitedAtEnd;

    Copying(Masking to) {
      super("output");
      this.to = to;
      setDaemon(true);
    }

    @Override
    public void run() {
      // Starting a command takes a few milliseconds, and the shortest ones end as quickly.
      while (from == null) {
        if (isInterrupted())
          return;
        Thread.yield();
      }
      copy(from);
    }

    /**
     * When the command ends, Java takes what is left in its own pipe and closes it, so what a program such as {@code tee}
     * still writes would be lost. It waits for this lock first, which is held until the output's own end. Only a command
     * that ends within a millisecond or so can be faster, and on Linux {@link OutputPipe} rules that out too.
     */
    private void copy(InputStream stream) {
      byte[] buffer = new byte[8192];
      synchronized (stream) {
        try {
          for (int length; (length = next(stream, buffer)) >= 0;)
            to.write(buffer, length);
        } catch (IOException closed) {
          // Mostly whoever read the output is gone. Closing it tells the command, as it would without keynest.
          notWritten(closed);
          try {
            stream.close();
          } catch (IOException over) {
            // It is closed either way.
          }
        }
      }
    }

    /** A full disk is a failure; a reader that left, as with {@code | head}, is not. Windows doesn't tell them apart. */
    private void notWritten(IOException failure) {
      if (!host.windows() && !OutputPipe.nobodyReads(failure))
        failed = true;
    }

    private int next(InputStream stream, byte[] buffer) throws IOException {
      synchronized (this) {
        waiting = true;
        waitingSince = System.nanoTime();
      }
      int length = stream.read(buffer);
      synchronized (this) {
        waited += System.nanoTime() - waitingSince;
        waiting = false;
        read += Math.max(length, 0);
      }
      return length;
    }

    private synchronized long waitedSoFar() {
      return waiting ? waited + System.nanoTime() - waitingSince : waited;
    }

    synchronized void commandEnded() {
      readAtEnd = read;
      waitedAtEnd = waitedSoFar();
    }

    /**
     * Whether everything the command wrote itself was copied: nothing came for a while, or more came than could still
     * have been under way. Time spent writing doesn't count, so a slow reader loses nothing.
     */
    private synchronized boolean onlyLeftovers() {
      return waitedSoFar() - waitedAtEnd >= LEFTOVER_NANOS || read - readAtEnd > UNDER_WAY_BYTES;
    }

    void end() {
      try {
        while (isAlive() && !onlyLeftovers())
          join(50);
      } catch (InterruptedException ignored) {
        Thread.currentThread().interrupt();
      }
      try {
        to.finish();
      } catch (IOException closed) {
        notWritten(closed);
      }
    }
  }
}
