package dev.keynest.manager.keyring;

import dev.keynest.manager.config.VaultKeyProperties;
import dev.keynest.seal.KeynestSeal;
import dev.keynest.seal.SealV2Envelope;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Chooses the key that seals or opens one vault item (ADR-0026 §1 and §4).
 *
 * <ul>
 * <li><b>Keyring off:</b> the environment key, for every item, as before ADR-0026.</li>
 * <li><b>Keyring on, legacy writes:</b> an upgraded installation whose items still use the legacy key keeps writing with
 * it until the migration (a later step) is enabled.</li>
 * <li><b>Keyring on, data-key writes:</b> when no stored item uses the legacy key, for example on a new installation,
 * every write uses the user's data key, created on the user's first write in the same transaction and counted per
 * encryption. The write after the counter reaches the threshold first moves the key to {@code retiring} and creates the
 * user's next active key.</li>
 * </ul>
 *
 * <p>
 * Reads follow the envelope's own key ID: a {@code dk:} ID opens with that data key of the item's user only; another
 * Seal v2 key ID, or a Seal v1 envelope, opens with the legacy key; an {@code mk:} ID is refused. Every refusal is a
 * {@link DataKeyWrapFailure} with a fixed message.
 */
public final class VaultKeys implements AutoCloseable {

  /** ADR-0026 §1: data keys rotate after 2^28 encryptions. */
  public static final long ENCRYPTION_THRESHOLD = 1L << 28;
  private static final Set<MasterKeyState> UNWRAPPING_STATES = EnumSet.of(MasterKeyState.ACTIVE,
    MasterKeyState.RETIRING, MasterKeyState.RETIRED);

  /**
   * The key for sealing one item. The key bytes never leave this object: {@link #seal} uses them, and {@link #close()}
   * clears them.
   */
  public static final class WriteKey implements AutoCloseable {
    private final String keyId;
    private final byte[] key;
    private final boolean dataKey;

    /** Takes ownership of {@code key}. */
    private WriteKey(String keyId, byte[] key, boolean dataKey) {
      this.keyId = keyId;
      this.key = key;
      this.dataKey = dataKey;
    }

    /** The ID the envelope records. */
    public String keyId() {
      return keyId;
    }

    /** Whether it is a per-user data key, which always writes Seal v2 (ADR-0026 §4). */
    public boolean dataKey() {
      return dataKey;
    }

    /** Whether {@link #seal} writes Seal v2: when asked to, and always under a data key (ADR-0026 §4). */
    public boolean writesSealV2(boolean sealV2) {
      return sealV2 || dataKey;
    }

    /** Seals {@code plaintext} as Seal v2 when asked to or when this is a data key, otherwise as Seal v1. */
    public byte[] seal(KeynestSeal seal, byte[] plaintext, byte[] aad, boolean sealV2) {
      return writesSealV2(sealV2)
        ? seal.sealV2(plaintext, key, keyId, aad).toBytes()
        : seal.seal(plaintext, key, keyId, aad).toBytes();
    }

    @Override
    public void close() {
      Arrays.fill(key, (byte) 0);
    }

    @Override
    public String toString() {
      return "WriteKey[" + keyId + "]";
    }
  }

  private final KeyringHolder keyring;
  private final LegacyVaultKey legacy;
  private final boolean dataKeyWrites;
  private final UserDataKeyStore store;
  private final DataKeyWrapping wrapping;
  private final DataKeyCache cache;
  private final SecureRandom random;
  private final Clock clock;
  private final long threshold;
  private volatile boolean legacyRefused;

  private VaultKeys(KeyringHolder keyring, LegacyVaultKey legacy, boolean dataKeyWrites, UserDataKeyStore store,
    DataKeyWrapping wrapping, DataKeyCache cache, SecureRandom random, Clock clock, long threshold) {
    this.keyring = keyring;
    this.legacy = legacy;
    this.dataKeyWrites = dataKeyWrites;
    this.store = store;
    this.wrapping = wrapping;
    this.cache = cache;
    this.random = random;
    this.clock = clock;
    this.threshold = threshold;
  }

  /** Keyring off: the environment key for everything. */
  static VaultKeys off(LegacyVaultKey environmentKey) {
    return new VaultKeys(null, Objects.requireNonNull(environmentKey, "environmentKey"), false, null, null, null, null,
      null, 0);
  }

  /**
   * Keyring on, with a keyring that never changes while this object is used. {@code legacy} is empty when the keyring
   * holds no legacy key.
   */
  static VaultKeys on(KeyringFile keyring, Optional<LegacyVaultKey> legacy, boolean dataKeyWrites,
    UserDataKeyStore store, DataKeyWrapping wrapping, DataKeyCache cache, SecureRandom random, Clock clock,
    long threshold) {
    return on(new KeyringHolder(Objects.requireNonNull(keyring, "keyring")), legacy, dataKeyWrites, store, wrapping,
      cache, random, clock, threshold);
  }

  /**
   * Keyring on, with the running API's keyring, which a scheduled rotation may replace (ADR-0026 §3). {@code legacy}
   * is empty when the keyring holds no legacy key.
   */
  static VaultKeys on(KeyringHolder keyring, Optional<LegacyVaultKey> legacy, boolean dataKeyWrites,
    UserDataKeyStore store, DataKeyWrapping wrapping, DataKeyCache cache, SecureRandom random, Clock clock,
    long threshold) {
    if (!dataKeyWrites && legacy.isEmpty())
      throw new IllegalStateException("keyring refused: legacy writes need the legacy key");
    if (threshold < 1)
      throw new IllegalArgumentException("threshold must be positive");
    return new VaultKeys(Objects.requireNonNull(keyring, "keyring"), legacy.orElse(null), dataKeyWrites,
      Objects.requireNonNull(store, "store"), Objects.requireNonNull(wrapping, "wrapping"),
      Objects.requireNonNull(cache, "cache"), Objects.requireNonNull(random, "random"),
      Objects.requireNonNull(clock, "clock"), threshold);
  }

  /** ADR-0026 §4: from now on reads refuse items sealed with the legacy key, with their own fixed message. */
  VaultKeys refuseLegacy() {
    if (legacy != null)
      throw new IllegalStateException("keyring refused: the legacy floor is raised but the legacy key is loaded");
    legacyRefused = true;
    return this;
  }

  /**
   * Whether {@code envelope} is a Seal v2 envelope that names a per-user data key. Bookkeeping only: reads always parse
   * the envelope and look the key up among its owner's rows.
   */
  public static boolean namesDataKey(byte[] envelope) {
    return VaultEnvelopeInventory.refersToDataKey(envelope);
  }

  public boolean keyringEnabled() {
    return keyring != null;
  }

  /** Whether new writes use per-user data keys (and therefore Seal v2). */
  public boolean dataKeyWrites() {
    return dataKeyWrites;
  }

  /**
   * The key for sealing one of {@code userId}'s items. With data keys this creates or rotates the user's key and counts
   * the encryption, so it must run inside the item's write transaction, under the owner lock.
   */
  public WriteKey forWrite(UUID userId) {
    return forWrite(userId, 1);
  }

  /**
   * As {@link #forWrite(UUID)}, counting {@code encryptions} seals under the key: an item write seals its password and
   * its metadata with one key (ADR-0035 §1), so both count.
   */
  public WriteKey forWrite(UUID userId, int encryptions) {
    Objects.requireNonNull(userId, "userId");
    if (encryptions < 1)
      throw new IllegalArgumentException("encryptions must be at least 1");
    if (!dataKeyWrites)
      return new WriteKey(legacy.keyId(), legacy.keyCopy(), false);
    if (!TransactionSynchronizationManager.isActualTransactionActive())
      throw new IllegalStateException("data key writes need the vault write transaction");
    Instant now = clock.instant();
    UserDataKeyStore.Row active = store.findActive(userId).orElse(null);
    if (active != null && active.encryptions() >= threshold) {
      store.retire(userId, active.dataKeyId(), now);
      // ADR-0026 §1: a rotation that changes the key clears it from the cache; reads unwrap it again if needed.
      cache.remove(userId, active.dataKeyId());
      active = null;
    }
    String dataKeyId;
    byte[] key;
    if (active == null) {
      byte[] idBytes = new byte[KeyringKeyIds.ID_BYTES];
      random.nextBytes(idBytes);
      dataKeyId = KeyringKeyIds.dataKeyId(idBytes);
      key = new byte[DataKeyWrapping.KEY_LENGTH];
      random.nextBytes(key);
      // Held until this transaction completes, so a scheduled rotation waits for the new row and its re-wrap sees it.
      MasterKey master = keyring.holdUntilTransactionCompletes().active();
      byte[] masterKey = master.keyCopy();
      try {
        byte[] wrapped = wrapping.wrap(master.id(), masterKey, userId, dataKeyId, key);
        store.insertActive(userId, dataKeyId, wrapped, master.id(), now);
      } catch (RuntimeException e) {
        Arrays.fill(key, (byte) 0);
        throw e;
      } finally {
        Arrays.fill(masterKey, (byte) 0);
      }
      try {
        cache.put(userId, dataKeyId, key);
      } catch (RuntimeException e) {
        Arrays.fill(key, (byte) 0);
        throw e;
      }
    } else {
      dataKeyId = active.dataKeyId();
      key = dataKey(userId, dataKeyId);
    }
    boolean counted;
    try {
      counted = store.countEncryption(userId, dataKeyId, now, encryptions);
    } catch (RuntimeException e) {
      Arrays.fill(key, (byte) 0);
      throw e;
    }
    if (!counted) {
      Arrays.fill(key, (byte) 0);
      throw new IllegalStateException("data key refused: the active data key changed during this write");
    }
    return new WriteKey(dataKeyId, key, true);
  }

  /** The key that opens {@code envelope}, an item of {@code userId}. The caller owns and clears the returned copy. */
  public byte[] forRead(UUID userId, byte[] envelope) {
    Objects.requireNonNull(userId, "userId");
    Objects.requireNonNull(envelope, "envelope");
    if (keyring != null && envelope.length > 0 && envelope[0] == SealV2Envelope.VERSION_V2) {
      // A malformed envelope throws here, as the Seal reader would.
      String keyId = SealV2Envelope.fromBytes(envelope).keyId();
      if (KeyringKeyIds.isDataKeyId(keyId))
        return dataKey(userId, keyId);
      if (keyId.startsWith(KeyringKeyIds.DATA_PREFIX) || keyId.startsWith(KeyringKeyIds.MASTER_PREFIX))
        throw new DataKeyWrapFailure(DataKeyWrapFailure.Reason.WRONG_KEY_KIND);
    }
    if (legacyRefused)
      throw new DataKeyWrapFailure(DataKeyWrapFailure.Reason.LEGACY_FLOOR);
    if (legacy == null)
      throw new DataKeyWrapFailure(DataKeyWrapFailure.Reason.NO_LEGACY_KEY);
    return legacy.keyCopy();
  }

  private byte[] dataKey(UUID userId, String dataKeyId) {
    Optional<byte[]> cached = cache.get(userId, dataKeyId);
    if (cached.isPresent())
      return cached.get();
    UserDataKeyStore.Row row = store.find(userId, dataKeyId)
      .orElseThrow(() -> new DataKeyWrapFailure(DataKeyWrapFailure.Reason.UNKNOWN_DATA_KEY));
    byte[] key = wrapping.unwrap(row.wrappedKey(), userId, dataKeyId, this::masterKey);
    cache.put(userId, dataKeyId, key);
    return key;
  }

  private Optional<byte[]> masterKey(String masterKeyId) {
    return keyring.read(current -> unwrappingKey(current, masterKeyId).map(MasterKey::keyCopy));
  }

  /** Whether {@code keyring} has a master key that may unwrap data keys wrapped under {@code masterKeyId}. */
  static boolean canUnwrapWith(KeyringFile keyring, String masterKeyId) {
    return unwrappingKey(keyring, masterKeyId).isPresent();
  }

  /** The key in {@code keyring} that may unwrap data keys wrapped under {@code masterKeyId}. */
  static Optional<MasterKey> unwrappingKey(KeyringFile keyring, String masterKeyId) {
    return keyring.keys().stream()
      .filter(key -> key.id().equals(masterKeyId) && UNWRAPPING_STATES.contains(key.state()) && key.hasKeyBytes())
      .findFirst();
  }

  /**
   * The data key ID {@code envelope} names, when it is a Seal v2 envelope under a per-user data key. Bookkeeping only:
   * reads still resolve the key among its owner's rows.
   */
  public static Optional<String> dataKeyIdOf(byte[] envelope) {
    return VaultEnvelopeInventory.dataKeyIdOf(envelope);
  }

  /** Whether {@code envelope} names a data key that {@code userId} still has. */
  public boolean namesOwnDataKey(UUID userId, byte[] envelope) {
    if (store == null)
      return false;
    Optional<String> dataKeyId = dataKeyIdOf(envelope);
    return dataKeyId.isPresent() && store.find(userId, dataKeyId.get()).isPresent();
  }

  /**
   * Whether the next write would be protected only by the public demo key (ADR-0041 §3): the environment key itself. A
   * data key never is, because the keyring file refuses the demo mark on every master key that can wrap one.
   */
  public boolean writesUnderDemoKey() {
    if (dataKeyWrites)
      return false;
    byte[] key = legacy.keyCopy();
    try {
      return MessageDigest.isEqual(key, HexFormat.of().parseHex(VaultKeyProperties.DEMO_KEY_HEX));
    } finally {
      Arrays.fill(key, (byte) 0);
    }
  }

  /**
   * Whether {@code envelope}, an item of {@code userId}, is sealed with one of that user's retiring data keys, so the
   * background reseal moves it to the user's active key (ADR-0026 §3).
   */
  public boolean namesRetiringDataKey(UUID userId, byte[] envelope) {
    if (store == null)
      return false;
    Optional<String> dataKeyId = dataKeyIdOf(envelope);
    return dataKeyId.isPresent()
      && store.find(userId, dataKeyId.get()).map(row -> UserDataKeyStore.RETIRING.equals(row.state())).orElse(false);
  }

  /** Users that still have retiring data keys, in ID order after {@code after} ({@code null} for the first page). */
  public List<UUID> usersWithRetiringDataKeys(UUID after, int limit) {
    return store == null ? List.of() : store.usersWithRetiringKeys(after, limit);
  }

  /** The IDs of {@code userId}'s retiring data keys. */
  public List<String> retiringDataKeyIds(UUID userId) {
    return store == null ? List.of() : store.retiringKeyIds(userId);
  }

  /**
   * Deletes {@code userId}'s retiring data key {@code dataKeyId}, which no stored item names any more (ADR-0026 §3), and
   * drops it from the cache. The caller checks the items in the same transaction, under the owner lock.
   */
  public boolean deleteRetiringDataKey(UUID userId, String dataKeyId) {
    if (store == null || !store.deleteRetiring(userId, dataKeyId))
      return false;
    cache.remove(userId, dataKeyId);
    return true;
  }

  /** Drops cached data keys that have been idle too long; called on a schedule so idle keys leave without traffic. */
  void evictIdleKeys() {
    if (cache != null)
      cache.evictIdle();
  }

  /** Clears cached data keys. The legacy key belongs to {@link KeyringRuntime}, which clears it. */
  @Override
  public void close() {
    if (cache != null)
      cache.clear();
  }
}
