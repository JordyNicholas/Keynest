package dev.keynest.manager.vault;

import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * ADR-0028 §4: tells which opened secrets are the same without keeping any. Each is passed through HMAC-SHA-256 under a
 * random key that lives as long as this object; closing it clears the key and every tag it gave.
 */
final class SecretTags implements AutoCloseable {
  private static final String HMAC = "HmacSHA256";
  private static final SecureRandom RANDOM = new SecureRandom();
  private final byte[] key = new byte[32];
  private final Mac mac;
  private final List<byte[]> given = new ArrayList<>();

  SecretTags() {
    RANDOM.nextBytes(key);
    try {
      mac = Mac.getInstance(HMAC);
      mac.init(new SecretKeySpec(key, HMAC));
    } catch (GeneralSecurityException unavailable) {
      Arrays.fill(key, (byte) 0);
      throw new IllegalStateException("health check unavailable");
    }
  }

  /** The tag of one secret, equal for equal secrets only. The caller clears {@code secret}. */
  ByteBuffer of(byte[] secret) {
    byte[] tag = mac.doFinal(secret);
    given.add(tag);
    return ByteBuffer.wrap(tag);
  }

  @Override
  public void close() {
    Arrays.fill(key, (byte) 0);
    given.forEach(tag -> Arrays.fill(tag, (byte) 0));
    try {
      // Re-keyed with zeros, so its internal state no longer holds the key.
      mac.init(new SecretKeySpec(new byte[32], HMAC));
    } catch (GeneralSecurityException ignored) {
      // Nothing more to clear; the key array itself is already zeroed.
    }
  }
}
