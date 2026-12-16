package dev.keynest.manager.auth.secondfactor;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * Recovery codes (ADR-0029 §4): 16 characters from a 32-character alphabet without look-alikes (no I, O, 0 or 1), shown
 * as four groups of four, 80 bits each. The database keeps only a SHA-256 digest of the 16 characters; at 80 bits a
 * plain digest cannot be searched offline, so no hashing work or server key is needed.
 */
final class RecoveryCodes {
  static final int COUNT = 10;
  static final int LENGTH = 16;
  static final String ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";

  private RecoveryCodes() {
  }

  /** {@link #COUNT} new codes, in their display form. */
  static List<String> generate(SecureRandom random) {
    List<String> codes = new ArrayList<>(COUNT);
    for (int i = 0; i < COUNT; i++) {
      StringBuilder code = new StringBuilder(LENGTH + 3);
      for (int j = 0; j < LENGTH; j++) {
        if (j > 0 && j % 4 == 0)
          code.append('-');
        code.append(ALPHABET.charAt(random.nextInt(ALPHABET.length())));
      }
      codes.add(code.toString());
    }
    return codes;
  }

  /**
   * The 16 characters of a code as the owner may type it: any case, with or without the hyphens or spaces between
   * groups. Empty when it cannot be a recovery code.
   */
  static Optional<String> normalize(String typed) {
    if (typed == null || typed.length() > 64)
      return Optional.empty();
    StringBuilder value = new StringBuilder(LENGTH);
    for (char c : typed.toUpperCase(Locale.ROOT).toCharArray()) {
      if (c == '-' || c == ' ')
        continue;
      if (ALPHABET.indexOf(c) < 0 || value.length() == LENGTH)
        return Optional.empty();
      value.append(c);
    }
    return value.length() == LENGTH ? Optional.of(value.toString()) : Optional.empty();
  }

  /** The SHA-256 digest of a code's 16 characters, from its display or typed form. */
  static byte[] digest(String normalized) {
    try {
      return MessageDigest.getInstance("SHA-256").digest(normalized.getBytes(StandardCharsets.US_ASCII));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 unavailable");
    }
  }
}
