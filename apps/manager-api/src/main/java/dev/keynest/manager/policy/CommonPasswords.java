package dev.keynest.manager.policy;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Locale;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * The operator's optional file of common passwords (ADR-0030 §5, §9 question 3), which the length-and-blocklist preset
 * refuses. One password per line, matched exactly but ignoring case. Keynest ships no list and calls no breach
 * service.
 *
 * <p>
 * The file is read once when the API starts. A file that is set but missing, unreadable, not UTF-8, larger than
 * {@value #MAX_BYTES} bytes, longer than {@value #MAX_ENTRIES} entries or without a usable entry stops the start, so
 * an operator never believes a list is in force when it is not. Empty lines are skipped, and so are lines longer than
 * the preset's {@value #MAX_LENGTH} characters, which no password under it can match. Each entry is kept only as the first eight
 * bytes of the SHA-256 of its lower-case UTF-8 form, sorted, so a million entries take about 8 MB and no entry text
 * stays in memory. Nothing from the file is logged.
 */
@Component
public final class CommonPasswords {
  /** Largest file read, in bytes. */
  static final long MAX_BYTES = 128L * 1024 * 1024;
  /** Most entries read, counting lines skipped as too long but not empty lines. */
  static final int MAX_ENTRIES = 1_000_000;
  /** The preset's longest password, in characters. */
  static final int MAX_LENGTH = 128;
  /** Characters of one line kept while reading: two per character of the longest password, for surrogate pairs. */
  static final int MAX_LINE_CHARS = 2 * MAX_LENGTH;
  private static final Logger LOG = LoggerFactory.getLogger(CommonPasswords.class);
  private static final CommonPasswords NONE = new CommonPasswords(new long[0], 0);

  private final long[] digests;
  private final int skipped;

  @Autowired
  public CommonPasswords(@Value("${keynest.password-policy.common-passwords-file:}") String file) {
    this(file == null || file.isBlank() ? NONE : read(Path.of(file.strip())));
    if (file == null || file.isBlank())
      return;
    LOG.info("Common passwords file loaded: {} entries, {} lines longer than {} characters skipped. The "
      + "length-and-blocklist preset refuses these passwords.", digests.length, skipped, MAX_LENGTH);
  }

  private CommonPasswords(CommonPasswords loaded) {
    this(loaded.digests, loaded.skipped);
  }

  private CommonPasswords(long[] digests, int skipped) {
    this.digests = digests;
    this.skipped = skipped;
  }

  /** A list with no entries, for callers that run without the file. */
  public static CommonPasswords none() {
    return NONE;
  }

  /** Reads the list from {@code file}, as the API does at start. */
  static CommonPasswords read(Path file) {
    try {
      if (!Files.isRegularFile(file))
        throw new IllegalStateException("Common passwords file is missing or not a regular file");
      if (Files.size(file) > MAX_BYTES)
        throw new IllegalStateException("Common passwords file is larger than " + MAX_BYTES + " bytes");
    } catch (IOException unreadable) {
      throw new IllegalStateException("Common passwords file could not be read", unreadable);
    }
    var decoder = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
      .onUnmappableCharacter(CodingErrorAction.REPORT);
    MessageDigest sha256 = sha256();
    long[] read = new long[1024];
    int count = 0;
    int entries = 0;
    int tooLong = 0;
    try (InputStream in = Files.newInputStream(file);
      BufferedReader reader = new BufferedReader(new InputStreamReader(in, decoder))) {
      boolean first = true;
      for (String line = nextLine(reader); line != null; line = nextLine(reader)) {
        if (first && line.startsWith("\uFEFF"))
          line = line.substring(1);
        first = false;
        if (line.isEmpty())
          continue;
        if (++entries > MAX_ENTRIES)
          throw new IllegalStateException("Common passwords file has more than " + MAX_ENTRIES + " entries");
        if (line.length() > MAX_LINE_CHARS || line.codePointCount(0, line.length()) > MAX_LENGTH) {
          tooLong++;
          continue;
        }
        if (count == read.length)
          read = Arrays.copyOf(read, Math.min(MAX_ENTRIES, read.length * 2));
        read[count++] = digest(sha256, line);
      }
    } catch (CharacterCodingException notUtf8) {
      throw new IllegalStateException("Common passwords file is not UTF-8 text", notUtf8);
    } catch (IOException unreadable) {
      throw new IllegalStateException("Common passwords file could not be read", unreadable);
    }
    if (count == 0)
      throw new IllegalStateException("Common passwords file has no entries of " + MAX_LENGTH + " characters or fewer");
    long[] sorted = Arrays.copyOf(read, count);
    Arrays.sort(sorted);
    int unique = 0;
    for (int i = 0; i < sorted.length; i++) {
      if (i == 0 || sorted[i] != sorted[unique - 1])
        sorted[unique++] = sorted[i];
    }
    return new CommonPasswords(Arrays.copyOf(sorted, unique), tooLong);
  }

  /**
   * The next line without its line end, or {@code null} at the end of the file. Only the first
   * {@value #MAX_LINE_CHARS} + 2 characters of a line are kept, which is enough to count it as too long, so a file with
   * no line ends cannot fill memory.
   */
  private static String nextLine(BufferedReader reader) throws IOException {
    StringBuilder line = new StringBuilder();
    int c = reader.read();
    if (c < 0)
      return null;
    boolean cut = false;
    while (c >= 0 && c != '\n') {
      if (line.length() <= MAX_LINE_CHARS + 1)
        line.append((char) c);
      else
        cut = true;
      c = reader.read();
    }
    int end = line.length();
    if (!cut && end > 0 && line.charAt(end - 1) == '\r')
      line.setLength(end - 1);
    return line.toString();
  }

  /** Whether the operator set a list with at least one entry. */
  public boolean enabled() {
    return digests.length > 0;
  }

  /** Distinct entries in the list. */
  public int size() {
    return digests.length;
  }

  /** Lines skipped because they were longer than {@value #MAX_LENGTH} characters. */
  int skipped() {
    return skipped;
  }

  /** Whether {@code password}, ignoring case, is in the list. */
  public boolean contains(String password) {
    if (digests.length == 0 || password == null || password.isEmpty())
      return false;
    return Arrays.binarySearch(digests, digest(sha256(), password)) >= 0;
  }

  private static long digest(MessageDigest sha256, String text) {
    byte[] hash = sha256.digest(text.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8));
    long value = 0;
    for (int i = 0; i < Long.BYTES; i++)
      value = (value << 8) | (hash[i] & 0xffL);
    return value;
  }

  private static MessageDigest sha256() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException unavailable) {
      throw new IllegalStateException("SHA-256 unavailable", unavailable);
    }
  }
}
