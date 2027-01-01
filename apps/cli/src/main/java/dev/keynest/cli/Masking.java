package dev.keynest.cli;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;

/**
 * Copies a command's output and replaces each exact secret (ADR-0043 §7). It catches the common accident, a line that
 * prints the environment; an encoded, split or shortened secret passes.
 */
final class Masking {
  static final int MIN_LENGTH = 8;
  private static final int UNDECIDED = -1;
  private static final byte[] HIDDEN = "[hidden by Keynest]".getBytes(StandardCharsets.US_ASCII);

  /** Longest first, so a secret that starts with another one is hidden whole. */
  private final List<byte[]> secrets;
  private final OutputStream out;
  /** The bytes a secret can start with, so everything else is passed over quickly. */
  private final boolean[] starts = new boolean[256];
  private byte[] held = new byte[0];
  /** How many of the next bytes belong to a secret that is hidden already. */
  private int covered;
  private boolean over;

  Masking(Collection<Secret> secrets, Charset encoding, OutputStream out) {
    this.out = out;
    List<byte[]> forms = new ArrayList<>();
    for (Secret secret : secrets)
      if (secret.value().length() >= MIN_LENGTH) {
        String unix = secret.value().replace("\r\n", "\n");
        // A command can write a secret in either encoding, with either kind of line break and without the last one.
        for (String form : List.of(secret.value(), unix, unix.replace("\n", "\r\n"), withoutLastBreaks(unix),
          withoutLastBreaks(unix).replace("\n", "\r\n")))
          for (Charset charset : List.of(StandardCharsets.UTF_8, encoding))
            if (form.length() >= MIN_LENGTH && charset.newEncoder().canEncode(form)) {
              byte[] bytes = form.getBytes(charset);
              if (forms.stream().noneMatch(known -> Arrays.equals(known, bytes)))
                forms.add(bytes);
            }
      }
    forms.sort(Comparator.comparingInt((byte[] form) -> form.length).reversed());
    this.secrets = List.copyOf(forms);
    for (byte[] form : forms)
      starts[form[0] & 0xFF] = true;
  }

  private static String withoutLastBreaks(String text) {
    int end = text.length();
    while (end > 0 && text.charAt(end - 1) == '\n')
      end--;
    return text.substring(0, end);
  }

  /** What can't be part of a secret goes out at once. */
  synchronized void write(byte[] bytes, int length) throws IOException {
    // A secret could be half written already.
    if (over)
      return;
    byte[] all = Arrays.copyOf(held, held.length + length);
    System.arraycopy(bytes, 0, all, held.length, length);
    int at = pass(all, false);
    held = Arrays.copyOfRange(all, at, all.length);
    out.flush();
  }

  /** The output is over, or its end is no longer waited for: what was held back wasn't a whole secret. */
  synchronized void finish() throws IOException {
    over = true;
    pass(held, true);
    held = new byte[0];
    out.flush();
  }

  /** Writes everything that is decided and returns where the undecided rest starts. */
  private int pass(byte[] all, boolean last) throws IOException {
    int from = covered;
    int at = 0;
    for (; at < all.length; at++) {
      if (!starts[all[at] & 0xFF])
        continue;
      int found = secretAt(all, at, last);
      if (found == UNDECIDED)
        break;
      if (found == 0)
        continue;
      // Secrets that overlap are hidden together.
      if (at >= from) {
        out.write(all, from, at - from);
        out.write(HIDDEN);
      }
      from = Math.max(from, at + found);
    }
    if (at > from)
      out.write(all, from, at - from);
    covered = Math.max(0, from - at);
    return at;
  }

  /** The length of the longest secret that starts here, 0 for none, or UNDECIDED while a longer one can still follow. */
  private int secretAt(byte[] all, int at, boolean last) {
    for (byte[] secret : secrets) {
      int same = Arrays.mismatch(all, at, all.length, secret, 0, secret.length);
      if (same < 0 || same == secret.length)
        return secret.length;
      if (!last && at + same == all.length)
        return UNDECIDED;
    }
    return 0;
  }
}
