package dev.keynest.manager.keyring;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.Objects;

/**
 * The limits key (ADR-0027 §3): the key of the keyed digests that shared rate limits, sign-in budgets and known clients
 * store instead of client addresses and email addresses. Every API instance derives the same key, and a database reader
 * does not have it, so a stored digest cannot be checked against guessed inputs.
 *
 * <p>
 * The key is 32 bytes of HKDF-SHA-256 (RFC 5869) with an empty salt and the info {@value #LABEL}. Its input key material
 * is the active master key with the keyring on, and the environment vault key with the keyring off. Nothing new is
 * stored. A master key rotation changes the key, which resets every stored budget and known client once; this is
 * accepted (ADR-0027 §3).
 *
 * <p>
 * A digest is {@code HMAC-SHA-256(key, purposeLength (1) || purpose (ASCII) || value)}, so a digest for one purpose never
 * matches another purpose's digest of the same value.
 */
public final class LimitsKey implements AutoCloseable {

  static final String LABEL = "keynest-limits/v1";
  static final int KEY_LENGTH = 32;
  private static final String HMAC = "HmacSHA256";

  private final KeyringHolder keyring;
  private final Object lock = new Object();
  /** The derived key, and the master key ID it was derived from (null with the keyring off). Guarded by lock. */
  private byte[] key;
  private String derivedFrom;
  private boolean closed;

  private LimitsKey(KeyringHolder keyring, byte[] environmentKey) {
    this.keyring = keyring;
    if (environmentKey != null)
      this.key = derive(environmentKey);
  }

  /** The limits key of a running API: from its keyring when on, from its environment key when off. */
  public static LimitsKey of(KeyringRuntime runtime) {
    Objects.requireNonNull(runtime, "runtime");
    if (runtime.holder().isPresent())
      return new LimitsKey(runtime.holder().get(), null);
    LegacyVaultKey environment = runtime.legacyKey()
      .orElseThrow(() -> new IllegalStateException("limits key refused: the keyring is off and there is no vault key"));
    return fromEnvironment(environment);
  }

  static LimitsKey fromKeyring(KeyringHolder keyring) {
    return new LimitsKey(Objects.requireNonNull(keyring, "keyring"), null);
  }

  static LimitsKey fromEnvironment(LegacyVaultKey environment) {
    byte[] bytes = environment.keyCopy();
    try {
      return new LimitsKey(null, bytes);
    } finally {
      Arrays.fill(bytes, (byte) 0);
    }
  }

  /**
   * The keyed digest of {@code value} for {@code purpose}, 32 bytes. {@code purpose} names the kind of value, such as a
   * client bucket or an email address, in 1 to 64 ASCII characters.
   */
  public byte[] digest(String purpose, byte[] value) {
    byte[] label = purpose(purpose);
    Objects.requireNonNull(value, "value");
    byte[] current = currentKey();
    try {
      Mac mac = Mac.getInstance(HMAC);
      mac.init(new SecretKeySpec(current, HMAC));
      mac.update((byte) label.length);
      mac.update(label);
      mac.update(value);
      return mac.doFinal();
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("HMAC-SHA-256 is unavailable", e);
    } finally {
      Arrays.fill(current, (byte) 0);
    }
  }

  /** The keyed digest of the UTF-8 bytes of {@code value} for {@code purpose}. */
  public byte[] digest(String purpose, String value) {
    byte[] bytes = Objects.requireNonNull(value, "value").getBytes(StandardCharsets.UTF_8);
    try {
      return digest(purpose, bytes);
    } finally {
      Arrays.fill(bytes, (byte) 0);
    }
  }

  /** Clears the derived key. Later digests are refused. */
  @Override
  public void close() {
    synchronized (lock) {
      closed = true;
      if (key != null)
        Arrays.fill(key, (byte) 0);
      key = null;
      derivedFrom = null;
    }
  }

  /**
   * A copy of the key to use now. With the keyring on, the key is derived again when the active master key has changed;
   * master key IDs are never reused (a restore refuses duplicate IDs), so the ID alone says whether the key is current.
   * The keyring's read lock is never taken while holding the key's own lock, so a digest cannot wait behind a queued
   * keyring install while a vault write holds the read lock.
   */
  private byte[] currentKey() {
    if (keyring != null) {
      String activeId = keyring.read(current -> current.active().id());
      synchronized (lock) {
        if (closed)
          throw new IllegalStateException("limits key closed");
        if (activeId.equals(derivedFrom))
          return key.clone();
      }
      Derived fresh = keyring.read(current -> {
        MasterKey active = current.active();
        byte[] master = active.keyCopy();
        try {
          return new Derived(active.id(), derive(master));
        } finally {
          Arrays.fill(master, (byte) 0);
        }
      });
      synchronized (lock) {
        if (closed) {
          Arrays.fill(fresh.key(), (byte) 0);
          throw new IllegalStateException("limits key closed");
        }
        if (key != null)
          Arrays.fill(key, (byte) 0);
        key = fresh.key();
        derivedFrom = fresh.from();
        return key.clone();
      }
    }
    synchronized (lock) {
      if (closed)
        throw new IllegalStateException("limits key closed");
      return key.clone();
    }
  }

  /** A key derived from the master key {@code from}. */
  private record Derived(String from, byte[] key) {
  }

  private static byte[] derive(byte[] inputKey) {
    return KeyringCodes.hkdf(inputKey, LABEL.getBytes(StandardCharsets.US_ASCII), KEY_LENGTH);
  }

  private static byte[] purpose(String purpose) {
    Objects.requireNonNull(purpose, "purpose");
    if (purpose.isEmpty() || purpose.length() > 64 || !StandardCharsets.US_ASCII.newEncoder().canEncode(purpose))
      throw new IllegalArgumentException("limits key purpose must be 1 to 64 ASCII characters");
    return purpose.getBytes(StandardCharsets.US_ASCII);
  }
}
