package dev.keynest.manager.agent;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.regex.Pattern;

/** One-time codes and tokens: 32 random bytes each, kept only as SHA-256 digests (ADR-0044 §3). */
final class AgentSecrets {
  private static final Pattern TOKEN = Pattern.compile("kna_[A-Za-z0-9_-]{43}");
  private static final Pattern CODE = Pattern.compile("[A-Za-z0-9_-]{43}");
  private static final Pattern VERIFIER = Pattern.compile("[A-Za-z0-9\\-._~]{43,128}");
  private static final SecureRandom RANDOM = new SecureRandom();

  private AgentSecrets() {
  }

  static String newToken() {
    return "kna_" + newCode();
  }

  static String newCode() {
    byte[] bytes = new byte[32];
    RANDOM.nextBytes(bytes);
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
  }

  static boolean isToken(String text) {
    return text != null && TOKEN.matcher(text).matches();
  }

  static boolean isCode(String text) {
    return text != null && CODE.matcher(text).matches();
  }

  static byte[] digest(String secret) {
    try {
      return MessageDigest.getInstance("SHA-256").digest(secret.getBytes(StandardCharsets.US_ASCII));
    } catch (NoSuchAlgorithmException unavailable) {
      throw new IllegalStateException("SHA-256 is unavailable", unavailable);
    }
  }

  /** PKCE with S256: whether the secret's hash is the one the agent sent when it asked. */
  static boolean proves(String verifier, String challenge) {
    if (verifier == null || challenge == null || !VERIFIER.matcher(verifier).matches())
      return false;
    byte[] actual = Base64.getUrlEncoder().withoutPadding().encode(digest(verifier));
    return MessageDigest.isEqual(actual, challenge.getBytes(StandardCharsets.US_ASCII));
  }
}
