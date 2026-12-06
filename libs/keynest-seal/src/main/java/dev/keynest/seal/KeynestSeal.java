package dev.keynest.seal;

import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.Objects;
import java.util.Set;

/**
 * Keynest Seal toolkit: seal/open envelopes and Argon2id password hash/verify.
 *
 * <p>Intermediate {@code byte[]} buffers created inside seal/open/rewrap/fingerprint are
 * zeroed when practical. Caller-owned inputs (keys, plaintext) and returned plaintext are
 * not cleared — see ADR-0003 buffer-hygiene note for JVM limits.
 */
public final class KeynestSeal {

  private static final int GCM_TAG_BITS = 128;
  private static final int NONCE_LEN = 12;
  private static final int KEY_LEN = 32;

  private final SecureRandom random;

  public KeynestSeal() {
    this(new SecureRandom());
  }

  public KeynestSeal(SecureRandom random) {
    this.random = Objects.requireNonNull(random, "random");
  }

  public SealEnvelope seal(byte[] plaintext, byte[] key, String keyId) {
    return seal(plaintext, key, keyId, null);
  }

  public SealEnvelope seal(byte[] plaintext, byte[] key, String keyId, byte[] aad) {
    Objects.requireNonNull(plaintext, "plaintext");
    Objects.requireNonNull(key, "key");
    Objects.requireNonNull(keyId, "keyId");
    requireKeyLength(key);

    byte[] nonce = new byte[NONCE_LEN];
    random.nextBytes(nonce);
    byte[] keyIdBytes = keyId.getBytes(StandardCharsets.UTF_8);
    byte[] sealed = null;
    byte[] ciphertext = null;
    byte[] tag = null;

    try {
      Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
      SecretKey secretKey = new SecretKeySpec(key, "AES");
      cipher.init(Cipher.ENCRYPT_MODE, secretKey, new GCMParameterSpec(GCM_TAG_BITS, nonce));
      if (aad != null && aad.length > 0) {
        cipher.updateAAD(aad);
      }
      sealed = cipher.doFinal(plaintext);
      // Java returns ciphertext || tag
      int ctLen = sealed.length - 16;
      ciphertext = Arrays.copyOfRange(sealed, 0, ctLen);
      tag = Arrays.copyOfRange(sealed, ctLen, sealed.length);
      return new SealEnvelope(SealEnvelope.VERSION_V1, SealEnvelope.ALG_AES_256_GCM, keyIdBytes, nonce, ciphertext,
        tag);
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("seal failed", e);
    } finally {
      // Envelope stores defensive copies; local intermediates can be wiped.
      SensitiveBuffers.clear(sealed, ciphertext, tag, nonce, keyIdBytes);
    }
  }

  public byte[] open(SealEnvelope envelope, byte[] key) {
    return open(envelope, key, null);
  }

  public byte[] open(SealEnvelope envelope, byte[] key, byte[] aad) {
    Objects.requireNonNull(envelope, "envelope");
    Objects.requireNonNull(key, "key");
    requireKeyLength(key);

    if (envelope.version() != SealEnvelope.VERSION_V1) {
      throw new IllegalArgumentException("unsupported envelope version: " + envelope.version());
    }
    if (envelope.algorithmId() != SealEnvelope.ALG_AES_256_GCM) {
      throw new IllegalArgumentException("unsupported algorithm: " + envelope.algorithmId());
    }

    byte[] ciphertext = envelope.ciphertext();
    byte[] tag = envelope.tag();
    byte[] sealed = new byte[ciphertext.length + tag.length];
    System.arraycopy(ciphertext, 0, sealed, 0, ciphertext.length);
    System.arraycopy(tag, 0, sealed, ciphertext.length, tag.length);

    try {
      Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
      SecretKey secretKey = new SecretKeySpec(key, "AES");
      cipher.init(Cipher.DECRYPT_MODE, secretKey, new GCMParameterSpec(GCM_TAG_BITS, envelope.nonce()));
      if (aad != null && aad.length > 0) {
        cipher.updateAAD(aad);
      }
      return cipher.doFinal(sealed);
    } catch (GeneralSecurityException e) {
      throw new IllegalArgumentException("open failed: integrity check or key mismatch", e);
    } finally {
      SensitiveBuffers.clear(ciphertext, tag, sealed);
    }
  }

  /**
   * Re-encrypts an envelope under a new key without changing the plaintext.
   * Uses the same AAD binding on open and seal; produces a new nonce and {@code newKeyId}.
   */
  public SealEnvelope rewrap(SealEnvelope envelope, byte[] oldKey, byte[] newKey, String newKeyId) {
    return rewrap(envelope, oldKey, newKey, newKeyId, null);
  }

  public SealEnvelope rewrap(SealEnvelope envelope, byte[] oldKey, byte[] newKey, String newKeyId, byte[] aad) {
    Objects.requireNonNull(newKeyId, "newKeyId");
    byte[] plaintext = open(envelope, oldKey, aad);
    try {
      return seal(plaintext, newKey, newKeyId, aad);
    } finally {
      SensitiveBuffers.clear(plaintext);
    }
  }

  /**
   * Seals as Seal v2 suite {@code 0x0001} (ADR-0024): the header, including {@code keyId}, is authenticated. Provisional
   * library API until D6; v1 {@link #seal} is unchanged and remains the default.
   *
   * @throws SealFormatException if {@code keyId} is not 1–255 bytes of UTF-8 without NUL
   */
  public SealV2Envelope sealV2(byte[] plaintext, byte[] key, String keyId, byte[] aad) {
    Objects.requireNonNull(plaintext, "plaintext");
    Objects.requireNonNull(key, "key");
    requireKeyLength(key);
    byte[] keyIdBytes = SealV2Envelope.keyIdBytes(keyId);
    byte[] header = SealV2Envelope.header(SealV2Envelope.SUITE_AES_256_GCM, keyIdBytes);
    byte[] fullAad = SealV2Envelope.aad(header, aad);
    byte[] nonce = new byte[NONCE_LEN];
    random.nextBytes(nonce);
    byte[] sealed = null;
    byte[] ciphertext = null;
    byte[] tag = null;
    try {
      Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
      cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(GCM_TAG_BITS, nonce));
      cipher.updateAAD(fullAad);
      sealed = cipher.doFinal(plaintext);
      int ctLen = sealed.length - SealV2Envelope.TAG_LEN;
      ciphertext = Arrays.copyOfRange(sealed, 0, ctLen);
      tag = Arrays.copyOfRange(sealed, ctLen, sealed.length);
      return new SealV2Envelope(SealV2Envelope.SUITE_AES_256_GCM, keyIdBytes, nonce, ciphertext, tag);
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("seal failed", e);
    } finally {
      SensitiveBuffers.clear(sealed, ciphertext, tag, nonce, fullAad, keyIdBytes, header);
    }
  }

  /**
   * Opens a Seal v2 envelope. A wrong key, a wrong caller AAD and any tampered byte all give the same
   * {@link SealAuthenticationException}. Provisional library API until D6.
   */
  public byte[] openV2(SealV2Envelope envelope, byte[] key, byte[] aad) {
    Objects.requireNonNull(envelope, "envelope");
    Objects.requireNonNull(key, "key");
    requireKeyLength(key);
    byte[] fullAad = SealV2Envelope.aad(envelope.header(), aad);
    byte[] ciphertext = envelope.ciphertext();
    byte[] tag = envelope.tag();
    byte[] sealed = new byte[ciphertext.length + tag.length];
    System.arraycopy(ciphertext, 0, sealed, 0, ciphertext.length);
    System.arraycopy(tag, 0, sealed, ciphertext.length, tag.length);
    try {
      Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
      cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"),
        new GCMParameterSpec(GCM_TAG_BITS, envelope.nonce()));
      cipher.updateAAD(fullAad);
      return cipher.doFinal(sealed);
    } catch (javax.crypto.AEADBadTagException e) {
      throw new SealAuthenticationException();
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("open failed", e);
    } finally {
      SensitiveBuffers.clear(ciphertext, tag, sealed, fullAad);
    }
  }

  /**
   * Opens serialized envelope bytes, detecting the version from the first byte and accepting only the versions in
   * {@code allowed}. A version that is unknown or not allowed is a {@link SealFormatException}. The v1 path is the
   * unchanged {@link #open(SealEnvelope, byte[], byte[])}, so v1 failures stay plain {@link IllegalArgumentException}s
   * with the v1 messages. Provisional library API until D6.
   */
  public byte[] open(byte[] raw, byte[] key, byte[] aad, Set<SealFormat> allowed) {
    Objects.requireNonNull(raw, "raw");
    Objects.requireNonNull(allowed, "allowed");
    if (raw.length > 0 && raw[0] == SealEnvelope.VERSION_V1 && allowed.contains(SealFormat.V1))
      return open(SealEnvelope.fromBytes(raw), key, aad);
    if (raw.length > 0 && raw[0] == SealV2Envelope.VERSION_V2 && allowed.contains(SealFormat.V2))
      return openV2(SealV2Envelope.fromBytes(raw), key, aad);
    throw new SealFormatException();
  }

  /**
   * Migrates a v1 envelope to v2 (ADR-0024 §5): opens it as v1 and seals the same plaintext as v2 under the same
   * caller AAD. Neither the plaintext nor the caller AAD changes. Provisional library API until D6.
   */
  public SealV2Envelope rewrapToV2(SealEnvelope envelope, byte[] oldKey, byte[] newKey, String newKeyId, byte[] aad) {
    SensitiveBuffers.clear(SealV2Envelope.keyIdBytes(newKeyId));
    byte[] plaintext = open(envelope, oldKey, aad);
    try {
      return sealV2(plaintext, newKey, newKeyId, aad);
    } finally {
      SensitiveBuffers.clear(plaintext);
    }
  }

  /**
   * Re-encrypts a v2 envelope under a new key and key ID; plaintext and caller AAD are unchanged. Provisional library
   * API until D6.
   */
  public SealV2Envelope rewrapV2(SealV2Envelope envelope, byte[] oldKey, byte[] newKey, String newKeyId, byte[] aad) {
    SensitiveBuffers.clear(SealV2Envelope.keyIdBytes(newKeyId));
    byte[] plaintext = openV2(envelope, oldKey, aad);
    try {
      return sealV2(plaintext, newKey, newKeyId, aad);
    } finally {
      SensitiveBuffers.clear(plaintext);
    }
  }

  /** Fingerprint of a v2 envelope; it covers the authenticated header. Provisional library API until D6. */
  public String fingerprint(SealV2Envelope envelope) {
    return fingerprintOf(envelope.toBytes());
  }

  public String fingerprint(SealEnvelope envelope) {
    return fingerprintOf(envelope.toBytes());
  }

  private static String fingerprintOf(byte[] raw) {
    byte[] hash = null;
    byte[] truncated = null;
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      hash = digest.digest(raw);
      truncated = Arrays.copyOf(hash, 16);
      return Base64.getUrlEncoder().withoutPadding().encodeToString(truncated);
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("fingerprint failed", e);
    } finally {
      SensitiveBuffers.clear(raw, hash, truncated);
    }
  }

  public byte[] generateKey() {
    byte[] key = new byte[KEY_LEN];
    random.nextBytes(key);
    return key;
  }

  private static void requireKeyLength(byte[] key) {
    if (key.length != KEY_LEN) {
      throw new IllegalArgumentException("AES-256 key must be 32 bytes");
    }
  }
}
