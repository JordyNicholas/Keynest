package dev.keynest.cli;

import java.io.Console;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Arrays;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/** Where the run token comes from (ADR-0043 §7): a file or a variable, or typed at a terminal, never an argument. */
final class TokenSource {
  static final String TOKEN = "KEYNEST_TOKEN";
  static final String TOKEN_FILE = "KEYNEST_TOKEN_FILE";
  private static final Pattern FORM = Pattern.compile("keynest_run_[A-Za-z0-9_-]{43}");
  private static final int MAX_BYTES = 4096;

  private final Host host;
  private final Supplier<Console> terminal;
  private final Consumer<String> warnings;

  TokenSource(Host host, Supplier<Console> terminal, Consumer<String> warnings) {
    this.host = host;
    this.terminal = terminal;
    this.warnings = warnings;
  }

  String read(String chosenFile) throws RunFailure {
    String file = chosenFile;
    if (file == null) {
      String token = host.variable(TOKEN);
      if (token != null)
        return checked(token, "the value of " + TOKEN);
      file = host.variable(TOKEN_FILE);
    }
    if (file != null)
      return checked(fromFile(file), "what the token file holds");
    Console console = terminal.get();
    if (console == null)
      throw new RunFailure("no run token. Set " + TOKEN + " or " + TOKEN_FILE);
    char[] typed = console.readPassword("Run token: ");
    if (typed == null)
      throw new RunFailure("no run token was typed");
    try {
      return checked(new String(typed), "what you typed");
    } finally {
      Arrays.fill(typed, '\0');
    }
  }

  private static String checked(String token, String what) throws RunFailure {
    String stripped = token.strip();
    if (!FORM.matcher(stripped).matches())
      throw new RunFailure(what + " isn't a run token. A run token starts with keynest_run_");
    return stripped;
  }

  private String fromFile(String name) throws RunFailure {
    byte[] bytes = new byte[MAX_BYTES + 1];
    try {
      Path file = Path.of(name);
      if (Files.isDirectory(file))
        throw new RunFailure("the token file is a folder");
      warnIfShared(file);
      // Other ways to read ask for the size or position first, which a pipe such as <(command) doesn't have.
      try (InputStream in = new FileInputStream(file.toFile())) {
        bytes = Arrays.copyOf(bytes, in.readNBytes(bytes, 0, bytes.length));
      }
    } catch (IOException | InvalidPathException | SecurityException unreadable) {
      throw new RunFailure("can't read the token file. Check its path and permissions");
    }
    if (bytes.length > MAX_BYTES)
      throw new RunFailure("the token file is too large to hold a run token");
    try {
      return decode(bytes);
    } catch (CharacterCodingException notText) {
      throw new RunFailure("the token file isn't text");
    }
  }

  /** UTF-8, or the UTF-16 with a byte order mark that {@code >} writes in Windows PowerShell. */
  private static String decode(byte[] bytes) throws CharacterCodingException {
    Charset charset = StandardCharsets.UTF_8;
    int skip = 0;
    if (startsWith(bytes, 0xFF, 0xFE)) {
      charset = StandardCharsets.UTF_16LE;
      skip = 2;
    } else if (startsWith(bytes, 0xFE, 0xFF)) {
      charset = StandardCharsets.UTF_16BE;
      skip = 2;
    } else if (startsWith(bytes, 0xEF, 0xBB, 0xBF))
      skip = 3;
    return charset.newDecoder().decode(ByteBuffer.wrap(bytes, skip, bytes.length - skip)).toString();
  }

  private static boolean startsWith(byte[] bytes, int... mark) {
    if (bytes.length < mark.length)
      return false;
    for (int i = 0; i < mark.length; i++)
      if ((bytes[i] & 0xFF) != mark[i])
        return false;
    return true;
  }

  /** A warning and not a refusal: Docker and Kubernetes mount secrets readable for everyone. */
  private void warnIfShared(Path file) {
    try {
      if (!host.windows() && Files.getPosixFilePermissions(file).contains(PosixFilePermission.OTHERS_READ))
        warnings.accept("warning: every user of this machine can read the token file");
    } catch (IOException | UnsupportedOperationException unknown) {
      // Reading the file says what is wrong, if anything is.
    }
  }
}
