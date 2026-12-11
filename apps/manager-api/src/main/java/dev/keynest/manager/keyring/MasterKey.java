package dev.keynest.manager.keyring;

import java.time.Instant;
import java.util.Arrays;
import java.util.Objects;

/**
 * One key in the keyring file. The bytes are copied in and out, so callers can clear their copies. A retired key may
 * have had its bytes removed after the retention period.
 */
public final class MasterKey {

  public static final int KEY_LENGTH = 32;

  private final String id;
  private final MasterKeyState state;
  private final boolean demo;
  private final Instant createdAt;
  private final byte[] key;

  MasterKey(String id, MasterKeyState state, boolean demo, Instant createdAt, byte[] key) {
    this.id = Objects.requireNonNull(id, "id");
    this.state = Objects.requireNonNull(state, "state");
    this.demo = demo;
    this.createdAt = Objects.requireNonNull(createdAt, "createdAt");
    if (key != null && key.length != KEY_LENGTH)
      throw new IllegalArgumentException("master key must be 32 bytes");
    this.key = key == null ? null : key.clone();
  }

  public String id() {
    return id;
  }

  public MasterKeyState state() {
    return state;
  }

  /** True when this is the documented demo key, which the {@code prod} and {@code production} profiles refuse. */
  public boolean demo() {
    return demo;
  }

  public Instant createdAt() {
    return createdAt;
  }

  public boolean hasKeyBytes() {
    return key != null;
  }

  /** A fresh copy of the key bytes, which the caller clears after use. */
  public byte[] keyCopy() {
    if (key == null)
      throw new IllegalStateException("the key bytes were removed");
    return key.clone();
  }

  /** Constant-time comparison with candidate bytes. */
  boolean keyEquals(byte[] candidate) {
    return key != null && java.security.MessageDigest.isEqual(key, candidate);
  }

  byte[] keyBytesForEncoding() {
    return key;
  }

  /** Clears the key bytes held by this object, on a best-effort basis. */
  void destroy() {
    if (key != null)
      Arrays.fill(key, (byte) 0);
  }

  @Override
  public String toString() {
    return "MasterKey[" + id + ", " + state + (demo ? ", demo" : "") + "]";
  }
}
