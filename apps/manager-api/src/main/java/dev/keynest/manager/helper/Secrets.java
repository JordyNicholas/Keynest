package dev.keynest.manager.helper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.Optional;
import java.util.regex.Pattern;

/** A helper's start code and its session token: 32 random bytes each, stored only as a SHA-256 digest (ADR-0047 §6). */
final class Secrets {
  static final int DIGEST_BYTES = 32;
  static final String CODE = "keynest_start_";
  static final String SESSION = "keynest_helper_";
  private static final Pattern CODE_FORM = Pattern.compile(CODE + "[A-Za-z0-9_-]{43}");
  private static final Pattern SESSION_FORM = Pattern.compile(SESSION + "[A-Za-z0-9_-]{43}");
  private static final SecureRandom RANDOM = new SecureRandom();

  private Secrets() {
  }

  static String random(String prefix) {
    byte[] raw = new byte[32];
    RANDOM.nextBytes(raw);
    String text = prefix + Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
    Arrays.fill(raw, (byte) 0);
    return text;
  }

  static Optional<byte[]> codeDigest(String code) {
    return digest(CODE_FORM, code);
  }

  static Optional<byte[]> sessionDigest(String token) {
    return digest(SESSION_FORM, token);
  }

  private static Optional<byte[]> digest(Pattern form, String text) {
    return text != null && form.matcher(text).matches()
      ? Optional.of(sha256(text.getBytes(StandardCharsets.US_ASCII)))
      : Optional.empty();
  }

  static byte[] sha256(byte[] value) {
    try {
      return MessageDigest.getInstance("SHA-256").digest(value);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 unavailable");
    }
  }
}
