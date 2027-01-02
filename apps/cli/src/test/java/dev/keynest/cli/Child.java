package dev.keynest.cli;

import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.stream.IntStream;

/** The command that the tests let {@code keynest run} start. Its output is ASCII, so no system's encoding matters. */
public final class Child {
  private Child() {
  }

  public static void main(String[] args) throws Exception {
    PrintStream out = new PrintStream(System.out, true, StandardCharsets.US_ASCII);
    switch (args[0]) {
      case "env" -> {
        for (String name : List.of(args).subList(1, args.length))
          out.println(name + "=" + escaped(System.getenv(name)));
      }
      case "args" -> {
        for (String argument : List.of(args).subList(1, args.length))
          out.println("<" + escaped(argument) + ">");
      }
      case "print" -> {
        // The secret as it is, in two writes, then to the error output.
        byte[] value = System.getenv(args[1]).getBytes(StandardCharsets.UTF_8);
        System.out.write(value, 0, 5);
        System.out.flush();
        Thread.sleep(200);
        System.out.write(value, 5, value.length - 5);
        System.out.println();
        System.err.write(value);
        System.err.println();
      }
      case "input" -> out.println("read " + new String(System.in.readAllBytes(), StandardCharsets.US_ASCII).strip());
      case "exit" -> System.exit(Integer.parseInt(args[1]));
      case "wait" -> {
        // Says when it's ready, and ends with its own code when it is asked to stop.
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
          out.println("asked to stop");
          Runtime.getRuntime().halt(43);
        }));
        out.println("ready " + ProcessHandle.current().pid());
        Thread.sleep(60_000);
      }
      case "interrupts" -> {
        // Counts Ctrl+C, and lives on for a while after the first. Any other stop signal ends it with another code.
        var count = new java.util.concurrent.atomic.AtomicInteger();
        sun.misc.Signal.handle(new sun.misc.Signal("INT"), signal -> count.incrementAndGet());
        out.println("ready");
        while (count.get() == 0)
          Thread.sleep(20);
        Thread.sleep(700);
        out.println("interrupted " + count.get());
        System.exit(43);
      }
      case "lines" -> {
        // More than a pipe holds, and then the end.
        for (int i = 0; i < Integer.parseInt(args[1]); i++)
          System.out.println("line " + i);
      }
      case "endless" -> {
        while (!System.out.checkError())
          System.out.println("again");
        System.exit(44);
      }
      case "leave" -> {
        // Something that keeps the output open for longer than keynest waits, or as long as it is told to.
        Process left = new ProcessBuilder(ProcessHandle.current().info().command().orElseThrow(), "-cp",
          System.getProperty("java.class.path"), Child.class.getName(), "sleep", args.length > 1 ? args[1] : "20")
          .inheritIO().start();
        out.println("left " + left.pid());
      }
      case "sleep" -> Thread.sleep(args.length > 1 ? 1000L * Integer.parseInt(args[1]) : 20_000);
      case "helper" -> {
        // What a run of keynest helper gets, and its own exit code.
        out.println("folder " + escaped(java.nio.file.Path.of("").toRealPath().toString()));
        out.println("input " + System.in.readAllBytes().length);
        out.println("run " + System.getenv("KEYNEST_RUN"));
        out.println(args[1] + "=" + System.getenv(args[1]));
        System.exit(7);
      }
      case "family" -> {
        // A program that starts one, which starts another, and all go on.
        if (args.length == 1 || !args[1].equals("last")) {
          String next = args.length == 1 ? "first" : "last";
          new ProcessBuilder(ProcessHandle.current().info().command().orElseThrow(), "-cp",
            System.getProperty("java.class.path"), Child.class.getName(), "family", next).inheritIO().start();
        }
        if (args.length > 1)
          out.println((args[1].equals("first") ? "child " : "grandchild ") + ProcessHandle.current().pid());
        Thread.sleep(60_000);
      }
      default -> throw new IllegalArgumentException();
    }
  }

  static String escaped(String text) {
    if (text == null)
      return "(none)";
    var escaped = new StringBuilder();
    IntStream chars = text.chars();
    chars.forEach(c -> escaped.append(c < 0x20 || c > 0x7E ? String.format("{%04x}", c) : (char) c));
    return escaped.toString();
  }
}
