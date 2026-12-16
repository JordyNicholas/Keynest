package dev.keynest.manager.auth.secondfactor;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** RFC 6238 appendix B (SHA-1) and the window and replay rules of ADR-0029. */
class TotpTest {
  private static final byte[] RFC_SECRET = "12345678901234567890".getBytes(StandardCharsets.US_ASCII);

  @ParameterizedTest
  @CsvSource({"59,94287082", "1111111109,07081804", "1111111111,14050471", "1234567890,89005924", "2000000000,69279037",
    "20000000000,65353130"})
  void matchesTheRfcVectors(long seconds, String expected) {
    long step = Totp.step(Instant.ofEpochSecond(seconds));
    assertThat(Totp.code(RFC_SECRET, step, 8)).isEqualTo(expected);
    assertThat(Totp.code(RFC_SECRET, step, 6)).isEqualTo(expected.substring(2));
  }

  @Test
  void acceptsOneStepEitherSideAndNoMore() {
    long now = Totp.step(Instant.ofEpochSecond(1_700_000_000L));
    for (long offset = -1; offset <= 1; offset++)
      assertThat(Totp.match(RFC_SECRET, Totp.code(RFC_SECRET, now + offset, 6), now, null)).isEqualTo(now + offset);
    assertThat(Totp.match(RFC_SECRET, Totp.code(RFC_SECRET, now - 2, 6), now, null)).isEqualTo(-1);
    assertThat(Totp.match(RFC_SECRET, Totp.code(RFC_SECRET, now + 2, 6), now, null)).isEqualTo(-1);
  }

  @Test
  void refusesTheLastAcceptedStepAndAnyEarlierOne() {
    long now = Totp.step(Instant.ofEpochSecond(1_700_000_000L));
    String current = Totp.code(RFC_SECRET, now, 6);
    assertThat(Totp.match(RFC_SECRET, current, now, now)).isEqualTo(-1);
    assertThat(Totp.match(RFC_SECRET, current, now, now + 1)).isEqualTo(-1);
    assertThat(Totp.match(RFC_SECRET, current, now, now - 1)).isEqualTo(now);
    assertThat(Totp.match(RFC_SECRET, Totp.code(RFC_SECRET, now - 1, 6), now, now - 1)).isEqualTo(-1);
  }

  @Test
  void acceptsOnlySixAsciiDigits() {
    assertThat(Totp.wellFormed("012345")).isTrue();
    for (String bad : new String[]{null, "", "12345", "1234567", "12345a", "١٢٣٤٥٦", " 12345"})
      assertThat(Totp.wellFormed(bad)).isFalse();
    long now = Totp.step(Instant.ofEpochSecond(1_700_000_000L));
    assertThat(Totp.match(RFC_SECRET, "abcdef", now, null)).isEqualTo(-1);
  }

  @Test
  void encodesBase32WithoutPadding() {
    // RFC 4648 §10 test vectors, padding removed.
    assertThat(Base32.encode("".getBytes(StandardCharsets.US_ASCII))).isEmpty();
    assertThat(Base32.encode("f".getBytes(StandardCharsets.US_ASCII))).isEqualTo("MY");
    assertThat(Base32.encode("fo".getBytes(StandardCharsets.US_ASCII))).isEqualTo("MZXQ");
    assertThat(Base32.encode("foo".getBytes(StandardCharsets.US_ASCII))).isEqualTo("MZXW6");
    assertThat(Base32.encode("foob".getBytes(StandardCharsets.US_ASCII))).isEqualTo("MZXW6YQ");
    assertThat(Base32.encode("fooba".getBytes(StandardCharsets.US_ASCII))).isEqualTo("MZXW6YTB");
    assertThat(Base32.encode("foobar".getBytes(StandardCharsets.US_ASCII))).isEqualTo("MZXW6YTBOI");
    assertThat(Base32.encode(RFC_SECRET)).isEqualTo("GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ");
  }
}
