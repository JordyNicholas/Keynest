package dev.keynest.manager.auth.secondfactor;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Arrays;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Time-based one-time codes as RFC 6238 specifies (ADR-0029 §1): HMAC-SHA-1, six digits, 30-second steps, the current
 * step and one step either side, and never a step at or before the last accepted one. Written with the JDK's
 * {@link Mac} only and checked against the RFC 6238 test vectors.
 */
final class Totp {
  static final int DIGITS = 6;
  static final long STEP_SECONDS = 30;
  /** RFC 4226's recommended secret length. */
  static final int SECRET_BYTES = 20;
  static final int WINDOW = 1;
  private static final int[] POWERS = {1, 10, 100, 1_000, 10_000, 100_000, 1_000_000, 10_000_000, 100_000_000};

  private Totp() {
  }

  /** The time step of {@code now}: Unix seconds divided by 30. */
  static long step(Instant now) {
    return Math.floorDiv(now.getEpochSecond(), STEP_SECONDS);
  }

  /** The code for {@code step} with {@code digits} digits (6 in use; 8 for the RFC's test vectors). */
  static String code(byte[] secret, long step, int digits) {
    if (digits < 1 || digits > 8)
      throw new IllegalArgumentException("digits must be between 1 and 8");
    byte[] hash;
    try {
      Mac mac = Mac.getInstance("HmacSHA1");
      mac.init(new SecretKeySpec(secret, "HmacSHA1"));
      hash = mac.doFinal(ByteBuffer.allocate(Long.BYTES).putLong(step).array());
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("HMAC-SHA-1 unavailable");
    }
    try {
      // RFC 4226 §5.3 dynamic truncation.
      int offset = hash[hash.length - 1] & 0x0f;
      int binary = (hash[offset] & 0x7f) << 24 | (hash[offset + 1] & 0xff) << 16 | (hash[offset + 2] & 0xff) << 8
        | hash[offset + 3] & 0xff;
      String value = Integer.toString(binary % POWERS[digits]);
      return "0".repeat(digits - value.length()) + value;
    } finally {
      Arrays.fill(hash, (byte) 0);
    }
  }

  /**
   * The step that {@code code} matches within the window around {@code currentStep}, or {@code -1}. A step at or before
   * {@code lastStep} never matches (no replay). Every step in the window is computed and compared in constant time, so
   * the time taken does not say which step matched.
   */
  static long match(byte[] secret, String code, long currentStep, Long lastStep) {
    if (!wellFormed(code))
      return -1;
    byte[] presented = code.getBytes(StandardCharsets.US_ASCII);
    long matched = -1;
    for (long step = currentStep - WINDOW; step <= currentStep + WINDOW; step++) {
      byte[] expected = code(secret, step, DIGITS).getBytes(StandardCharsets.US_ASCII);
      boolean equal = MessageDigest.isEqual(expected, presented);
      boolean fresh = lastStep == null || step > lastStep;
      if (equal && fresh && matched < 0)
        matched = step;
    }
    return matched;
  }

  /** Six ASCII digits. */
  static boolean wellFormed(String code) {
    if (code == null || code.length() != DIGITS)
      return false;
    for (int i = 0; i < code.length(); i++)
      if (code.charAt(i) < '0' || code.charAt(i) > '9')
        return false;
    return true;
  }
}
