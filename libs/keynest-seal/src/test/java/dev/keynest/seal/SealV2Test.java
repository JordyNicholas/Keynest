package dev.keynest.seal;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Seal v2 suite {@code 0x0001} (ADR-0024): known answers from the independent {@code scripts/generate-seal-v2-vectors.py}
 * and the required negative, cross-version and compatibility evidence.
 */
class SealV2Test {
  private static final HexFormat HEX = HexFormat.of();
  private static final byte[] KEY = HEX.parseHex("000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f");
  private static final byte[] OTHER_KEY = HEX
    .parseHex("fffefdfcfbfaf9f8f7f6f5f4f3f2f1f0efeeedecebeae9e8e7e6e5e4e3e2e1e0");
  private static final byte[] AAD = "keynest.default.v1".getBytes(StandardCharsets.UTF_8);
  private static final byte[] SECRET = "synthetic-secret".getBytes(StandardCharsets.UTF_8);

  record Vector(String name, byte[] key, String keyId, byte[] nonce, byte[] plaintext, byte[] aad, byte[] envelope,
    String fingerprint) {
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
    try (InputStream in = SealV2Test.class.getResourceAsStream("seal-v2-known-answers.txt")) {
      if (in == null)
        throw new IllegalStateException("missing seal-v2-known-answers.txt");
      for (String line : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n")) {
        if (line.isBlank() || line.startsWith("#"))
          continue;
        String[] f = line.split("\\|", -1);
        if (f.length != 8)
          throw new IllegalStateException("malformed vector line");
        vectors.add(new Vector(f[0], HEX.parseHex(f[1]), new String(HEX.parseHex(f[2]), StandardCharsets.UTF_8),
          HEX.parseHex(f[3]), HEX.parseHex(f[4]), "-".equals(f[5]) ? null : HEX.parseHex(f[5]), HEX.parseHex(f[6]),
          f[7]));
      }
    }
    return vectors.stream();
  }

  private static byte[] v2Header(int suite, int flags, byte[] keyId, byte[] ext) {
    return ByteBuffer.allocate(5 + keyId.length + 2 + ext.length).put((byte) 2).putShort((short) suite)
      .put((byte) flags).put((byte) keyId.length).put(keyId).putShort((short) ext.length).put(ext).array();
  }

  private static byte[] withBody(byte[] header) {
    return ByteBuffer.allocate(header.length + 12 + 4 + 16).put(header).put(new byte[12]).put(new byte[4])
      .put(new byte[16]).array();
  }

  private static byte[] concat(byte[]... parts) {
    int length = 0;
    for (byte[] part : parts)
      length += part.length;
    var out = ByteBuffer.allocate(length);
    for (byte[] part : parts)
      out.put(part);
    return out.array();
  }

  // --- known answers -------------------------------------------------------------------------------------------------

  @Test
  void theVectorSetIsPinned() throws IOException {
    assertEquals(List.of("min-keyid-no-aad", "empty-aad-equals-no-aad", "empty-plaintext-with-aad",
      "item-aad-v1-layout", "multi-block-unicode-keyid-key-b", "max-keyid-255-bytes"),
      vectors().map(Vector::name).toList());
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("vectors")
  void sealV2ProducesTheKnownBytes(Vector vector) {
    var seal = new KeynestSeal(new FixedNonce(vector.nonce()));
    SealV2Envelope sealed = seal.sealV2(vector.plaintext(), vector.key(), vector.keyId(), vector.aad());
    assertArrayEquals(vector.envelope(), sealed.toBytes());
    assertEquals(vector.fingerprint(), seal.fingerprint(sealed));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("vectors")
  void theKnownBytesParseAndOpen(Vector vector) {
    var seal = new KeynestSeal();
    SealV2Envelope parsed = SealV2Envelope.fromBytes(vector.envelope());
    assertEquals(SealV2Envelope.SUITE_AES_256_GCM, parsed.suite());
    assertEquals(vector.keyId(), parsed.keyId());
    assertArrayEquals(vector.nonce(), parsed.nonce());
    assertEquals(16, parsed.tag().length);
    assertEquals(vector.plaintext().length, parsed.ciphertext().length);
    assertArrayEquals(vector.envelope(), parsed.toBytes());
    assertArrayEquals(vector.plaintext(), seal.openV2(parsed, vector.key(), vector.aad()));
    assertArrayEquals(vector.plaintext(),
      seal.open(vector.envelope(), vector.key(), vector.aad(), Set.of(SealFormat.V2)));
    if (vector.aad() == null || vector.aad().length == 0) {
      assertArrayEquals(vector.plaintext(), seal.openV2(parsed, vector.key(), null));
      assertArrayEquals(vector.plaintext(), seal.openV2(parsed, vector.key(), new byte[0]));
    } else {
      assertThrows(SealAuthenticationException.class, () -> seal.openV2(parsed, vector.key(), null));
      assertThrows(SealAuthenticationException.class, () -> seal.openV2(parsed, vector.key(), new byte[0]));
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("vectors")
  void everySingleBitFlipIsRefused(Vector vector) {
    var seal = new KeynestSeal();
    int headerLength = 5 + vector.keyId().getBytes(StandardCharsets.UTF_8).length + 2;
    for (int at = 0; at < vector.envelope().length; at++) {
      for (int bit = 0x01; bit <= 0x80; bit <<= 1) {
        byte[] tampered = vector.envelope().clone();
        tampered[at] ^= (byte) bit;
        try {
          seal.open(tampered, vector.key(), vector.aad(), Set.of(SealFormat.V2));
          fail("byte " + at + " bit " + bit + " opened");
        } catch (SealAuthenticationException authentication) {
          // Header bytes that still parse (keyId content), the nonce, ciphertext and tag fail authentication.
        } catch (SealFormatException format) {
          assertTrue(at < headerLength, "only header bytes may fail parsing, byte " + at);
        }
      }
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("vectors")
  void aWrongKeyOrCallerAadIsTheSameAuthenticationFailure(Vector vector) {
    var seal = new KeynestSeal();
    SealV2Envelope parsed = SealV2Envelope.fromBytes(vector.envelope());
    byte[] otherKey = vector.key().clone();
    otherKey[31] ^= 0x01;
    var wrongKey = assertThrows(SealAuthenticationException.class, () -> seal.openV2(parsed, otherKey, vector.aad()));
    var wrongAad = assertThrows(SealAuthenticationException.class,
      () -> seal.openV2(parsed, vector.key(), "other".getBytes(StandardCharsets.UTF_8)));
    assertEquals(wrongKey.getMessage(), wrongAad.getMessage());
    assertEquals("Seal v2 authentication failed", wrongKey.getMessage());
  }

  // --- parser refusals ------------------------------------------------------------------------------------------------

  @Test
  void aWellFormedSkeletonParses() {
    // Guards the refusal tests below: they change exactly one thing in this skeleton.
    var parsed = SealV2Envelope.fromBytes(withBody(v2Header(1, 0, new byte[]{'k'}, new byte[0])));
    assertEquals("k", parsed.keyId());
    assertEquals(4, parsed.ciphertext().length);
  }

  @ParameterizedTest
  @ValueSource(ints = {0x0000, 0x0002, 0x00ff, 0x0100, 0x0101, 0x0102, 0x01ff, 0x8000, 0xff00, 0xffff})
  void unknownReservedAndPrivateSuitesAreRefused(int suite) {
    assertFormat(withBody(v2Header(suite, 0, new byte[]{'k'}, new byte[0])));
  }

  @ParameterizedTest
  @ValueSource(ints = {0x01, 0x02, 0x80, 0xff})
  void nonZeroFlagsAreRefused(int flags) {
    assertFormat(withBody(v2Header(1, flags, new byte[]{'k'}, new byte[0])));
  }

  @Test
  void keyIdRefusals() {
    assertFormat(withBody(v2Header(1, 0, new byte[0], new byte[0])));
    assertFormat(withBody(v2Header(1, 0, new byte[]{'a', 0, 'b'}, new byte[0])));
    for (byte[] invalid : List.of(new byte[]{(byte) 0xc3, 0x28}, new byte[]{(byte) 0xc0, (byte) 0xaf},
      new byte[]{(byte) 0xed, (byte) 0xa0, (byte) 0x80}, new byte[]{(byte) 0xff}, new byte[]{(byte) 0xe2, (byte) 0x82}))
      assertFormat(withBody(v2Header(1, 0, invalid, new byte[0])));
  }

  @Test
  void extRefusals() {
    // Well-formed TLV entries: suite 0x0001 allows none.
    assertFormat(withBody(v2Header(1, 0, new byte[]{'k'}, new byte[]{0x01, 0x00, 0x00})));
    assertFormat(withBody(v2Header(1, 0, new byte[]{'k'}, new byte[]{0x01, 0x00, 0x01, 0x07})));
    // Entries that do not consume extLen exactly, and reserved types.
    assertFormat(withBody(v2Header(1, 0, new byte[]{'k'}, new byte[]{0x01})));
    assertFormat(withBody(v2Header(1, 0, new byte[]{'k'}, new byte[]{0x01, 0x00})));
    assertFormat(withBody(v2Header(1, 0, new byte[]{'k'}, new byte[]{0x01, 0x00, 0x02, 0x07})));
    assertFormat(withBody(v2Header(1, 0, new byte[]{'k'}, new byte[]{0x01, 0x00, 0x00, 0x05})));
    assertFormat(withBody(v2Header(1, 0, new byte[]{'k'}, new byte[]{(byte) 0x80, 0x00, 0x00})));
    // extLen beyond the input.
    byte[] header = v2Header(1, 0, new byte[]{'k'}, new byte[0]);
    header[header.length - 1] = 0x7f;
    assertFormat(concat(header, new byte[30]));
  }

  @Test
  void truncatedInputIsRefusedAtEveryLength() {
    byte[] valid = new KeynestSeal().sealV2(new byte[0], KEY, "kid", null).toBytes();
    for (int length = 0; length < valid.length; length++)
      assertFormat(java.util.Arrays.copyOf(valid, length));
    assertFormat(new byte[]{1, 1, 0, 0});
  }

  @Test
  void extendedInputFailsAuthentication() {
    var seal = new KeynestSeal();
    byte[] valid = seal.sealV2(SECRET, KEY, "kid", AAD).toBytes();
    assertThrows(SealAuthenticationException.class,
      () -> seal.open(concat(valid, new byte[]{0}), KEY, AAD, Set.of(SealFormat.V2)));
  }

  @Test
  void formatErrorsEchoNoInput() {
    var refused = assertThrows(SealFormatException.class, () -> SealV2Envelope
      .fromBytes(withBody(v2Header(0x4142, 0, "secret-kid".getBytes(StandardCharsets.UTF_8), new byte[0]))));
    assertEquals("envelope format refused", refused.getMessage());
  }

  private static void assertFormat(byte[] raw) {
    assertThrows(SealFormatException.class, () -> SealV2Envelope.fromBytes(raw));
    assertThrows(SealFormatException.class, () -> new KeynestSeal().open(raw, KEY, AAD, Set.of(SealFormat.V2)));
  }

  // --- sealing input checks -------------------------------------------------------------------------------------------

  @Test
  void sealV2RefusesKeyIdsOutsideTheFormat() {
    var seal = new KeynestSeal();
    for (String keyId : List.of("", "x".repeat(256), "雪".repeat(86), "a\u0000b", "\ud800", "a\udc00b"))
      assertThrows(SealFormatException.class, () -> seal.sealV2(SECRET, KEY, keyId, AAD));
    assertEquals("x".repeat(255), seal.sealV2(SECRET, KEY, "x".repeat(255), AAD).keyId());
    assertEquals("雪".repeat(85), seal.sealV2(SECRET, KEY, "雪".repeat(85), AAD).keyId());
    assertThrows(IllegalArgumentException.class, () -> seal.sealV2(SECRET, new byte[16], "kid", AAD));
  }

  // --- cross-version substitution -------------------------------------------------------------------------------------

  @Test
  void v2BodyReEncodedAsV1FailsAuthentication() {
    var seal = new KeynestSeal();
    SealV2Envelope v2 = seal.sealV2(SECRET, KEY, "kid-1", AAD);
    var v1 = new SealEnvelope(SealEnvelope.VERSION_V1, SealEnvelope.ALG_AES_256_GCM,
      "kid-1".getBytes(StandardCharsets.UTF_8), v2.nonce(), v2.ciphertext(), v2.tag());
    byte[] raw = v1.toBytes();
    // Well-formed v1: it parses, and only authentication refuses it, with and without the caller AAD.
    SealEnvelope parsed = SealEnvelope.fromBytes(raw);
    assertThrows(IllegalArgumentException.class, () -> seal.open(parsed, KEY, AAD));
    assertThrows(IllegalArgumentException.class, () -> seal.open(parsed, KEY, null));
    var refused = assertThrows(IllegalArgumentException.class,
      () -> seal.open(raw, KEY, AAD, EnumSet.allOf(SealFormat.class)));
    assertTrue(refused.getMessage().startsWith("open failed"));
  }

  @Test
  void v1BodyReEncodedAsV2FailsAuthentication() {
    var seal = new KeynestSeal();
    for (byte[] callerAad : java.util.Arrays.asList(AAD, null)) {
      SealEnvelope v1 = seal.seal(SECRET, KEY, "kid-1", callerAad);
      byte[] raw = concat(v2Header(1, 0, "kid-1".getBytes(StandardCharsets.UTF_8), new byte[0]), v1.nonce(),
        v1.ciphertext(), v1.tag());
      SealV2Envelope parsed = SealV2Envelope.fromBytes(raw);
      assertThrows(SealAuthenticationException.class, () -> seal.openV2(parsed, KEY, callerAad));
      assertThrows(SealAuthenticationException.class,
        () -> seal.open(raw, KEY, callerAad, EnumSet.allOf(SealFormat.class)));
    }
  }

  // --- version detection and compatibility ----------------------------------------------------------------------------

  @Test
  void openAcceptsOnlyAllowedVersions() {
    var seal = new KeynestSeal();
    byte[] v1 = seal.seal(SECRET, KEY, "kid", AAD).toBytes();
    byte[] v2 = seal.sealV2(SECRET, KEY, "kid", AAD).toBytes();
    assertArrayEquals(SECRET, seal.open(v1, KEY, AAD, EnumSet.allOf(SealFormat.class)));
    assertArrayEquals(SECRET, seal.open(v2, KEY, AAD, EnumSet.allOf(SealFormat.class)));
    assertArrayEquals(SECRET, seal.open(v1, KEY, AAD, Set.of(SealFormat.V1)));
    assertThrows(SealFormatException.class, () -> seal.open(v2, KEY, AAD, Set.of(SealFormat.V1)));
    assertThrows(SealFormatException.class, () -> seal.open(v1, KEY, AAD, Set.of(SealFormat.V2)));
    assertThrows(SealFormatException.class, () -> seal.open(v1, KEY, AAD, Set.of()));
    byte[] v3 = v2.clone();
    v3[0] = 3;
    assertThrows(SealFormatException.class, () -> seal.open(v3, KEY, AAD, EnumSet.allOf(SealFormat.class)));
    assertThrows(SealFormatException.class, () -> seal.open(new byte[0], KEY, AAD, EnumSet.allOf(SealFormat.class)));
  }

  @Test
  void rewrapToV2PreservesPlaintextAndCallerAad() {
    var seal = new KeynestSeal();
    for (byte[] callerAad : java.util.Arrays.asList(AAD, null)) {
      SealEnvelope v1 = seal.seal(SECRET, KEY, "old", callerAad);
      SealV2Envelope v2 = seal.rewrapToV2(v1, KEY, OTHER_KEY, "new", callerAad);
      assertEquals("new", v2.keyId());
      assertArrayEquals(SECRET, seal.openV2(v2, OTHER_KEY, callerAad));
      assertThrows(SealAuthenticationException.class, () -> seal.openV2(v2, KEY, callerAad));
      // The v1 envelope is untouched and still opens.
      assertArrayEquals(SECRET, seal.open(v1, KEY, callerAad));
    }
    SealEnvelope v1 = seal.seal(SECRET, KEY, "old", AAD);
    assertThrows(IllegalArgumentException.class, () -> seal.rewrapToV2(v1, OTHER_KEY, KEY, "new", AAD));
  }

  @Test
  void rewrapChecksTheNewKeyIdBeforeDecrypting() {
    var seal = new KeynestSeal();
    SealEnvelope v1 = seal.seal(SECRET, KEY, "old", AAD);
    SealV2Envelope v2 = seal.sealV2(SECRET, KEY, "old", AAD);
    // With the wrong old key, a key-ID refusal (not an authentication failure) proves the check runs first.
    assertThrows(SealFormatException.class, () -> seal.rewrapToV2(v1, OTHER_KEY, KEY, "", AAD));
    assertThrows(SealFormatException.class, () -> seal.rewrapV2(v2, OTHER_KEY, KEY, "a\u0000b", AAD));
    assertThrows(NullPointerException.class, () -> seal.rewrapToV2(v1, KEY, KEY, null, AAD));
  }

  @Test
  void rewrapV2ChangesKeyAndKeyIdOnly() {
    var seal = new KeynestSeal();
    SealV2Envelope first = seal.sealV2(SECRET, KEY, "a", AAD);
    SealV2Envelope second = seal.rewrapV2(first, KEY, OTHER_KEY, "b", AAD);
    assertEquals("b", second.keyId());
    assertArrayEquals(SECRET, seal.openV2(second, OTHER_KEY, AAD));
    assertThrows(SealAuthenticationException.class, () -> seal.rewrapV2(first, OTHER_KEY, KEY, "c", AAD));
  }

  @Test
  void theV2LayoutIsThreeBytesLargerThanV1ForTheSameKeyId() {
    var seal = new KeynestSeal();
    assertEquals(seal.seal(SECRET, KEY, "kid-1", AAD).toBytes().length + 3,
      seal.sealV2(SECRET, KEY, "kid-1", AAD).toBytes().length);
  }
}
