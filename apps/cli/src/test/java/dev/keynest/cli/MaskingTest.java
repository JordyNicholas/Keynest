package dev.keynest.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

class MaskingTest {
  private static final String HIDDEN = "[hidden by Keynest]";
  private final ByteArrayOutputStream out = new ByteArrayOutputStream();

  private Masking masking(String... secrets) {
    return new Masking(List.of(secrets).stream().map(value -> new Secret("A", value)).toList(),
      StandardCharsets.ISO_8859_1, out);
  }

  private void write(Masking masking, String text) throws IOException {
    byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
    masking.write(bytes, bytes.length);
  }

  private static void copy(Masking masking, byte[] bytes) throws IOException {
    masking.write(bytes, bytes.length);
    masking.finish();
  }

  private String written() {
    return out.toString(StandardCharsets.UTF_8);
  }

  @Test
  void hidesEachExactSecretAndNothingElse() throws IOException {
    copy(masking("s3cret-value", "short"), "A=s3cret-value short s3cret-valu s3cret-values3cret-value".getBytes());
    assertEquals("A=" + HIDDEN + " short s3cret-valu " + HIDDEN + HIDDEN, written());
  }

  @Test
  void hidesASecretSplitAcrossWritesAndHoldsBackOnlyWhatMayBeOne() throws IOException {
    var masking = masking("abcabcabd");
    write(masking, "Password: abcabc");
    assertEquals("Password: ", written());
    write(masking, "abd!");
    assertEquals("Password: " + HIDDEN + "!", written());
    write(masking, "abcabcabcabd");
    assertEquals("Password: " + HIDDEN + "!abc" + HIDDEN, written());
    write(masking, "ab");
    masking.finish();
    assertEquals("Password: " + HIDDEN + "!abc" + HIDDEN + "ab", written());
  }

  @Test
  void aSecretThatStartsWithAnotherIsHiddenWhole() throws IOException {
    var masking = masking("password", "password-longer");
    write(masking, "password-lon");
    assertEquals("", written());
    write(masking, "ger password-x password");
    masking.finish();
    assertEquals(HIDDEN + " " + HIDDEN + "-x " + HIDDEN, written());
  }

  @Test
  void hidesEitherLineBreakAndEitherEncoding() throws IOException {
    var masking = masking("line one\nliné two");
    write(masking, "<line one\r\nliné two><line one\nliné two>");
    byte[] other = "<line one\nliné two>".getBytes(StandardCharsets.ISO_8859_1);
    masking.write(other, other.length);
    masking.finish();
    assertEquals(("<" + HIDDEN + ">").repeat(3), written());
  }

  @Test
  void aSecretIsHiddenWithoutItsLastLineBreakToo() throws IOException {
    copy(masking("tok_synthetic_1\n", "sevenup\n"), "{\"t\":\"tok_synthetic_1\"} tok_synthetic_1\n sevenup".getBytes());
    assertEquals("{\"t\":\"" + HIDDEN + "\"} " + HIDDEN + " sevenup", written());
  }

  @Test
  void secretsThatOverlapAreHiddenTogether() throws IOException {
    var masking = masking("abcdefgh", "efghijklmnop");
    write(masking, "<abcdefgh");
    write(masking, "ijkl");
    write(masking, "mnop><abcdefghijk>");
    masking.finish();
    assertEquals("<" + HIDDEN + "><" + HIDDEN + "ijk>", written());
  }

  /** What the whole text should become, worked out the slow and simple way. */
  private static String expected(String text, String... secrets) {
    var hidden = new StringBuilder();
    int covered = 0;
    for (int at = 0; at < text.length(); at++) {
      int longest = 0;
      for (String secret : secrets)
        if (text.startsWith(secret, at))
          longest = Math.max(longest, secret.length());
      if (longest > 0 && at >= covered)
        hidden.append(HIDDEN);
      covered = Math.max(covered, longest > 0 ? at + longest : 0);
      if (at >= covered)
        hidden.append(text.charAt(at));
    }
    return hidden.toString();
  }

  /** However the output is cut into pieces, every secret in the whole is hidden, and nothing else. */
  @Test
  void theCutsMakeNoDifference() throws IOException {
    var random = new Random(43);
    String[] secrets = {"abababac", "abababacab", "acababab", "bababacabab", "xabababacabx"};
    for (int round = 0; round < 3000; round++) {
      var text = new StringBuilder();
      for (int i = 0; i < 25; i++)
        text
          .append(random.nextInt(3) == 0 ? secrets[random.nextInt(secrets.length)] : random.nextBoolean() ? "ab" : "x");
      byte[] bytes = text.toString().getBytes(StandardCharsets.UTF_8);
      out.reset();
      var pieces = masking(secrets);
      for (int at = 0; at < bytes.length;) {
        int length = Math.min(1 + random.nextInt(7), bytes.length - at);
        pieces.write(java.util.Arrays.copyOfRange(bytes, at, at + length), length);
        at += length;
      }
      pieces.finish();
      assertEquals(expected(text.toString(), secrets), written());
    }
  }
}
