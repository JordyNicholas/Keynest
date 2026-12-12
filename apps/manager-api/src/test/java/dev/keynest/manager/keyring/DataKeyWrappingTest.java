package dev.keynest.manager.keyring;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import dev.keynest.manager.keyring.DataKeyWrapFailure.Reason;
import dev.keynest.manager.keyring.DataKeyWrapping.MasterKeyLookup;
import dev.keynest.seal.KeynestSeal;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Data key wrapping (ADR-0026 part 1): known answers from the independent
 * {@code scripts/generate-data-key-wrap-vectors.py} and the required negative evidence for the wrap path.
 */
class DataKeyWrappingTest {
  private static final HexFormat HEX = HexFormat.of();
  private static final String MASTER_ID = "mk:0123456789abcdef0123456789abcdef";
  private static final String OTHER_MASTER_ID = "mk:00000000000000000000000000000001";
  private static final String DATA_ID = "dk:fedcba9876543210fedcba9876543210";
  private static final UUID USER = UUID.fromString("3f2504e0-4f89-41d3-9a0c-0305e82c3301");
  private static final UUID OTHER_USER = UUID.fromString("3f2504e0-4f89-41d3-9a0c-0305e82c3302");

  record Vector(String name, String masterKeyId, byte[] masterKey, UUID userId, String dataKeyId, byte[] dataKey,
    byte[] nonce, byte[] aad, byte[] wrapped) {
    @Override
    public String toString() {
      return name;
    }
  }

  private static final class FixedNonce extends SecureRandom {
    private static final long serialVersionUID = 1L;
    private final byte[] nonce;
    private boolean used;

    FixedNonce(byte[] nonce) {
      this.nonce = nonce.clone();
    }

    @Override
    public void nextBytes(byte[] bytes) {
      if (used || bytes.length != nonce.length)
        throw new IllegalStateException("unexpected randomness request");
      used = true;
      System.arraycopy(nonce, 0, bytes, 0, bytes.length);
    }
  }

  static Stream<Vector> vectors() throws IOException {
    List<Vector> vectors = new ArrayList<>();
    try (InputStream in = DataKeyWrappingTest.class.getResourceAsStream("data-key-wrap-known-answers.txt")) {
      if (in == null)
        throw new IllegalStateException("missing data-key-wrap-known-answers.txt");
      for (String line : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n")) {
        if (line.isBlank() || line.startsWith("#"))
          continue;
        String[] f = line.split("\\|", -1);
        if (f.length != 9)
          throw new IllegalStateException("malformed vector line");
        vectors.add(new Vector(f[0], f[1], HEX.parseHex(f[2]), UUID.fromString(f[3]), f[4], HEX.parseHex(f[5]),
          HEX.parseHex(f[6]), HEX.parseHex(f[7]), HEX.parseHex(f[8])));
      }
    }
    return vectors.stream();
  }

  private static Vector vector(String name) throws IOException {
    return vectors().filter(v -> v.name().equals(name)).findFirst().orElseThrow();
  }

  private static MasterKeyLookup only(String masterKeyId, byte[] masterKey) {
    return id -> masterKeyId.equals(id) ? Optional.of(masterKey.clone()) : Optional.empty();
  }

  private static DataKeyWrapFailure refused(Reason reason, Executable call) {
    DataKeyWrapFailure failure = assertThrows(DataKeyWrapFailure.class, call);
    assertEquals(reason, failure.reason());
    return failure;
  }

  // --- known answers -------------------------------------------------------------------------------------------------

  @Test
  void theVectorSetIsPinned() throws IOException {
    assertEquals(List.of("zero-ids", "typical-ids", "all-ff-ids-key-b", "same-data-key-other-user"),
      vectors().map(Vector::name).toList());
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("vectors")
  void theAadHasTheKnownLayout(Vector vector) {
    assertArrayEquals(vector.aad(), DataKeyWrapping.aad(vector.userId(), vector.dataKeyId()));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("vectors")
  void wrapProducesTheKnownBytes(Vector vector) {
    var wrapping = new DataKeyWrapping(new KeynestSeal(new FixedNonce(vector.nonce())));
    assertArrayEquals(vector.wrapped(),
      wrapping.wrap(vector.masterKeyId(), vector.masterKey(), vector.userId(), vector.dataKeyId(), vector.dataKey()));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("vectors")
  void theKnownBytesUnwrap(Vector vector) {
    var wrapping = new DataKeyWrapping(new KeynestSeal());
    assertArrayEquals(vector.dataKey(), wrapping.unwrap(vector.wrapped(), vector.userId(), vector.dataKeyId(),
      only(vector.masterKeyId(), vector.masterKey())));
  }

  @Test
  void theSameDataKeyForAnotherUserWrapsToOtherBytes() throws IOException {
    Vector typical = vector("typical-ids");
    Vector other = vector("same-data-key-other-user");
    assertArrayEquals(typical.dataKey(), other.dataKey());
    assertArrayEquals(typical.nonce(), other.nonce());
    assertNotEquals(HEX.formatHex(typical.wrapped()), HEX.formatHex(other.wrapped()));
  }

  @Test
  void aRandomDataKeyRoundTrips() {
    var seal = new KeynestSeal();
    var wrapping = new DataKeyWrapping(seal);
    byte[] master = seal.generateKey();
    byte[] data = seal.generateKey();
    byte[] wrapped = wrapping.wrap(MASTER_ID, master, USER, DATA_ID, data);
    assertArrayEquals(data, wrapping.unwrap(wrapped, USER, DATA_ID, only(MASTER_ID, master)));
  }

  // --- moved, relabelled, wrong master key ---------------------------------------------------------------------------

  @Test
  void aWrappedKeyMovedToAnotherUserIsRefused() throws IOException {
    Vector v = vector("typical-ids");
    refused(Reason.AUTHENTICATION, () -> new DataKeyWrapping(new KeynestSeal()).unwrap(v.wrapped(), OTHER_USER,
      v.dataKeyId(), only(v.masterKeyId(), v.masterKey())));
  }

  @Test
  void aRelabelledDataKeyIdIsRefused() throws IOException {
    Vector v = vector("typical-ids");
    refused(Reason.AUTHENTICATION, () -> new DataKeyWrapping(new KeynestSeal()).unwrap(v.wrapped(), v.userId(),
      "dk:fedcba9876543210fedcba9876543211", only(v.masterKeyId(), v.masterKey())));
  }

  @Test
  void anotherUsersWrappedKeyUnderTheSameIdIsRefused() throws IOException {
    Vector other = vector("same-data-key-other-user");
    refused(Reason.AUTHENTICATION, () -> new DataKeyWrapping(new KeynestSeal()).unwrap(other.wrapped(), USER,
      other.dataKeyId(), only(other.masterKeyId(), other.masterKey())));
  }

  @Test
  void theWrongMasterKeyBytesAreRefused() throws IOException {
    Vector v = vector("typical-ids");
    byte[] wrongKey = v.masterKey().clone();
    wrongKey[0] ^= 0x01;
    refused(Reason.AUTHENTICATION, () -> new DataKeyWrapping(new KeynestSeal()).unwrap(v.wrapped(), v.userId(),
      v.dataKeyId(), only(v.masterKeyId(), wrongKey)));
  }

  @Test
  void anEnvelopeRelabelledToAnotherHeldMasterKeyIsRefused() throws IOException {
    Vector v = vector("typical-ids");
    byte[] relabelled = v.wrapped().clone();
    byte[] from = v.masterKeyId().getBytes(StandardCharsets.US_ASCII);
    byte[] to = OTHER_MASTER_ID.getBytes(StandardCharsets.US_ASCII);
    assertEquals(from.length, to.length);
    // Header: version (1), suite (2), flags (1), key ID length (1), then the key ID.
    System.arraycopy(to, 0, relabelled, 5, to.length);
    MasterKeyLookup both = id -> Optional.ofNullable(
      v.masterKeyId().equals(id) ? v.masterKey().clone() : OTHER_MASTER_ID.equals(id) ? v.masterKey().clone() : null);
    refused(Reason.AUTHENTICATION,
      () -> new DataKeyWrapping(new KeynestSeal()).unwrap(relabelled, v.userId(), v.dataKeyId(), both));
  }

  @Test
  void unwrapClearsTheMasterKeyCopyItWasGiven() throws IOException {
    Vector v = vector("typical-ids");
    List<byte[]> handedOut = new ArrayList<>();
    MasterKeyLookup lookup = id -> {
      byte[] copy = v.masterKey().clone();
      handedOut.add(copy);
      return Optional.of(copy);
    };
    var wrapping = new DataKeyWrapping(new KeynestSeal());
    assertArrayEquals(v.dataKey(), wrapping.unwrap(v.wrapped(), v.userId(), v.dataKeyId(), lookup));
    refused(Reason.AUTHENTICATION, () -> wrapping.unwrap(v.wrapped(), OTHER_USER, v.dataKeyId(), lookup));
    assertEquals(2, handedOut.size());
    for (byte[] copy : handedOut)
      assertArrayEquals(new byte[DataKeyWrapping.KEY_LENGTH], copy);
  }

  @Test
  void anUnknownMasterKeyIsRefused() throws IOException {
    Vector v = vector("typical-ids");
    refused(Reason.UNKNOWN_MASTER_KEY, () -> new DataKeyWrapping(new KeynestSeal()).unwrap(v.wrapped(), v.userId(),
      v.dataKeyId(), only(OTHER_MASTER_ID, v.masterKey())));
  }

  @Test
  void aMasterKeyOfTheWrongLengthIsRefusedAsUnknown() throws IOException {
    Vector v = vector("typical-ids");
    refused(Reason.UNKNOWN_MASTER_KEY, () -> new DataKeyWrapping(new KeynestSeal()).unwrap(v.wrapped(), v.userId(),
      v.dataKeyId(), only(v.masterKeyId(), new byte[16])));
  }

  // --- key kinds -----------------------------------------------------------------------------------------------------

  @ParameterizedTest
  @ValueSource(strings = {"dk:0123456789abcdef0123456789abcdef", "vault-v1", "mk:0123456789ABCDEF0123456789ABCDEF",
    "mk:0123456789abcdef0123456789abcde", "mk:0123456789abcdef0123456789abcdef0", "MK:0123456789abcdef0123456789abcdef",
    "mk:0123456789abcdeg0123456789abcdef", "mk-0123456789abcdef0123456789abcdef"})
  void wrapRefusesAWrappingKeyIdThatIsNotAMasterKeyId(String keyId) {
    var seal = new KeynestSeal();
    refused(Reason.WRONG_KEY_KIND,
      () -> new DataKeyWrapping(seal).wrap(keyId, seal.generateKey(), USER, DATA_ID, seal.generateKey()));
  }

  @ParameterizedTest
  @ValueSource(strings = {"mk:fedcba9876543210fedcba9876543210", "vault-v1", "dk:FEDCBA9876543210FEDCBA9876543210",
    "dk:fedcba9876543210fedcba987654321", "dk:fedcba9876543210fedcba98765432100",
    "dk:fedcba9876543210fedcba987654321 "})
  void bothPathsRefuseADataKeyIdOfTheWrongKind(String dataKeyId) throws IOException {
    var seal = new KeynestSeal();
    var wrapping = new DataKeyWrapping(seal);
    refused(Reason.WRONG_KEY_KIND,
      () -> wrapping.wrap(MASTER_ID, seal.generateKey(), USER, dataKeyId, seal.generateKey()));
    Vector v = vector("typical-ids");
    refused(Reason.WRONG_KEY_KIND,
      () -> wrapping.unwrap(v.wrapped(), v.userId(), dataKeyId, only(v.masterKeyId(), v.masterKey())));
  }

  @ParameterizedTest
  @ValueSource(strings = {"dk:0123456789abcdef0123456789abcdef", "vault-v1", "mk:0123456789ABCDEF0123456789ABCDEF"})
  void unwrapRefusesAnEnvelopeWhoseAuthenticatedKeyIdIsNotAMasterKeyId(String keyId) {
    var seal = new KeynestSeal();
    byte[] key = seal.generateKey();
    byte[] envelope = seal.sealV2(seal.generateKey(), key, keyId, DataKeyWrapping.aad(USER, DATA_ID)).toBytes();
    AtomicInteger lookups = new AtomicInteger();
    refused(Reason.WRONG_KEY_KIND, () -> new DataKeyWrapping(seal).unwrap(envelope, USER, DATA_ID, id -> {
      lookups.incrementAndGet();
      return Optional.of(key);
    }));
    assertEquals(0, lookups.get(), "the lookup must not run for a key ID of the wrong kind");
  }

  // --- malformed input -----------------------------------------------------------------------------------------------

  @Test
  void aSealV1EnvelopeIsRefusedAsMalformed() {
    var seal = new KeynestSeal();
    byte[] key = seal.generateKey();
    byte[] v1 = seal.seal(seal.generateKey(), key, MASTER_ID, DataKeyWrapping.aad(USER, DATA_ID)).toBytes();
    refused(Reason.MALFORMED, () -> new DataKeyWrapping(seal).unwrap(v1, USER, DATA_ID, only(MASTER_ID, key)));
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "02", "020001000000", "ff"})
  void garbageIsRefusedAsMalformed(String hex) {
    var seal = new KeynestSeal();
    refused(Reason.MALFORMED,
      () -> new DataKeyWrapping(seal).unwrap(HEX.parseHex(hex), USER, DATA_ID, only(MASTER_ID, seal.generateKey())));
  }

  @Test
  void anUnwrappedKeyThatIsNot32BytesIsRefusedAsMalformed() {
    var seal = new KeynestSeal();
    byte[] master = seal.generateKey();
    byte[] shortKey = seal.sealV2(new byte[16], master, MASTER_ID, DataKeyWrapping.aad(USER, DATA_ID)).toBytes();
    refused(Reason.MALFORMED, () -> new DataKeyWrapping(seal).unwrap(shortKey, USER, DATA_ID, only(MASTER_ID, master)));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("vectors")
  void everySingleBitFlipIsRefused(Vector vector) {
    var wrapping = new DataKeyWrapping(new KeynestSeal());
    MasterKeyLookup lookup = only(vector.masterKeyId(), vector.masterKey());
    for (int at = 0; at < vector.wrapped().length; at++) {
      for (int bit = 0x01; bit <= 0x80; bit <<= 1) {
        byte[] tampered = vector.wrapped().clone();
        tampered[at] ^= (byte) bit;
        try {
          wrapping.unwrap(tampered, vector.userId(), vector.dataKeyId(), lookup);
          fail("byte " + at + " bit " + bit + " unwrapped");
        } catch (DataKeyWrapFailure expected) {
          // Every refusal is a fixed failure: malformed, wrong kind, unknown master key or authentication.
        }
      }
    }
  }

  @Test
  void wrapRefusesKeysThatAreNot32Bytes() {
    var seal = new KeynestSeal();
    var wrapping = new DataKeyWrapping(seal);
    assertThrows(IllegalArgumentException.class,
      () -> wrapping.wrap(MASTER_ID, new byte[16], USER, DATA_ID, seal.generateKey()));
    assertThrows(IllegalArgumentException.class,
      () -> wrapping.wrap(MASTER_ID, seal.generateKey(), USER, DATA_ID, new byte[31]));
  }

  // --- fixed errors --------------------------------------------------------------------------------------------------

  @Test
  void failuresCarryAFixedMessageAndNoInput() throws IOException {
    Vector v = vector("typical-ids");
    var wrapping = new DataKeyWrapping(new KeynestSeal());
    List<DataKeyWrapFailure> failures = List.of(
      refused(Reason.AUTHENTICATION,
        () -> wrapping.unwrap(v.wrapped(), OTHER_USER, v.dataKeyId(), only(v.masterKeyId(), v.masterKey()))),
      refused(Reason.UNKNOWN_MASTER_KEY,
        () -> wrapping.unwrap(v.wrapped(), v.userId(), v.dataKeyId(), only(OTHER_MASTER_ID, v.masterKey()))),
      refused(Reason.WRONG_KEY_KIND,
        () -> wrapping.unwrap(v.wrapped(), v.userId(), v.masterKeyId(), only(v.masterKeyId(), v.masterKey()))),
      refused(Reason.MALFORMED,
        () -> wrapping.unwrap(new byte[]{2}, v.userId(), v.dataKeyId(), only(v.masterKeyId(), v.masterKey()))));
    List<String> inputs = List.of(v.masterKeyId().substring(3), v.dataKeyId().substring(3), v.userId().toString(),
      OTHER_USER.toString(), HEX.formatHex(v.masterKey()), HEX.formatHex(v.dataKey()));
    for (DataKeyWrapFailure failure : failures) {
      assertEquals(expectedMessage(failure.reason()), failure.getMessage());
      String message = failure.getMessage().toLowerCase(Locale.ROOT);
      for (String input : inputs)
        assertFalse(message.contains(input), "message must not echo input");
      assertNull(failure.getCause());
      assertEquals(0, failure.getStackTrace().length);
    }
  }

  private static String expectedMessage(Reason reason) {
    return switch (reason) {
      case WRONG_KEY_KIND -> "data key refused: wrong key kind";
      case UNKNOWN_MASTER_KEY -> "data key refused: unknown master key";
      case MALFORMED -> "data key refused: malformed";
      case AUTHENTICATION -> "data key refused: authentication failed";
      case UNKNOWN_DATA_KEY -> "data key refused: unknown data key";
      case NO_LEGACY_KEY -> "vault key refused: the keyring has no legacy key";
      case LEGACY_FLOOR -> "vault key refused: the legacy key is below keynest.keyring.legacy-floor";
    };
  }

  // --- key IDs -------------------------------------------------------------------------------------------------------

  @ParameterizedTest
  @ValueSource(strings = {"mk:0123", "mk:x", "dk:abc", "dk:anything"})
  void aLegacyKeyIdWithAKeyringPrefixCollides(String legacy) {
    assertTrue(KeyringKeyIds.collidesWithKeyringPrefix(legacy));
  }

  @ParameterizedTest
  @ValueSource(strings = {"vault-v1", "MK:0123", "mk", "k", "kéy-雪", "xmk:0123"})
  void otherLegacyKeyIdsDoNotCollide(String legacy) {
    assertFalse(KeyringKeyIds.collidesWithKeyringPrefix(legacy));
  }

  @ParameterizedTest
  @NullAndEmptySource
  @ValueSource(strings = {"mk:", "dk:", "mk:0123456789abcdef0123456789abcdef"})
  void onlyWellFormedDataKeyIdsAreDataKeyIds(String keyId) {
    assertFalse(KeyringKeyIds.isDataKeyId(keyId));
  }

  @Test
  void idsFormatFromSixteenBytes() {
    byte[] id = HEX.parseHex("fedcba9876543210fedcba9876543210");
    assertEquals(DATA_ID, KeyringKeyIds.dataKeyId(id));
    assertEquals("mk:fedcba9876543210fedcba9876543210", KeyringKeyIds.masterKeyId(id));
    assertTrue(KeyringKeyIds.isDataKeyId(KeyringKeyIds.dataKeyId(id)));
    assertTrue(KeyringKeyIds.isMasterKeyId(KeyringKeyIds.masterKeyId(id)));
    assertArrayEquals(id, KeyringKeyIds.dataKeyIdBytes(DATA_ID));
    assertThrows(IllegalArgumentException.class, () -> KeyringKeyIds.dataKeyId(new byte[15]));
    assertThrows(IllegalArgumentException.class, () -> KeyringKeyIds.masterKeyId(new byte[17]));
  }
}
