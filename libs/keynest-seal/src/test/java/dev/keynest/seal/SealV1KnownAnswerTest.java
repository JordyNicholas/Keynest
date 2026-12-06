package dev.keynest.seal;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Fixed-nonce Seal v1 known answers (ADR-0024, required evidence 1). The vectors come from the independent
 * {@code scripts/generate-seal-v1-vectors.py}, which never calls Java. They must stay byte-identical through the whole
 * Seal v2 rollout: a change here is a Seal v1 format change and needs its own accepted ADR.
 */
class SealV1KnownAnswerTest {
  private static final String RESOURCE = "seal-v1-known-answers.txt";
  private static final HexFormat HEX = HexFormat.of();

  record Vector(String name, byte[] key, String keyId, byte[] nonce, byte[] plaintext, byte[] aad, byte[] envelope,
    String fingerprint) {
    @Override
    public String toString() {
      return name;
    }
  }

  /** Hands out exactly one fixed nonce through the existing {@code KeynestSeal(SecureRandom)} seam. */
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
    try (InputStream in = SealV1KnownAnswerTest.class.getResourceAsStream(RESOURCE)) {
      if (in == null)
        throw new IllegalStateException("missing " + RESOURCE);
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

  @Test
  void theVectorSetIsPinned() throws IOException {
    var names = vectors().map(Vector::name).toList();
    assertEquals(List.of("empty-plaintext-no-aad", "empty-aad-equals-no-aad", "legacy-policy-id-aad",
      "opaque-binary-aad", "multi-block-key-b", "keyid-255-bytes", "keyid-empty", "keyid-300-bytes"), names);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("vectors")
  void sealProducesTheKnownBytes(Vector vector) {
    var seal = new KeynestSeal(new FixedNonce(vector.nonce()));
    SealEnvelope sealed = seal.seal(vector.plaintext(), vector.key(), vector.keyId(), vector.aad());
    assertArrayEquals(vector.envelope(), sealed.toBytes());
    assertEquals(vector.fingerprint(), seal.fingerprint(sealed));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("vectors")
  void theKnownBytesParseAndOpen(Vector vector) {
    var seal = new KeynestSeal();
    SealEnvelope parsed = SealEnvelope.fromBytes(vector.envelope());
    assertEquals(SealEnvelope.VERSION_V1, parsed.version());
    assertEquals(SealEnvelope.ALG_AES_256_GCM, parsed.algorithmId());
    assertEquals(vector.keyId(), new String(parsed.keyId(), StandardCharsets.UTF_8));
    assertArrayEquals(vector.nonce(), parsed.nonce());
    assertArrayEquals(vector.envelope(), parsed.toBytes());
    assertArrayEquals(vector.plaintext(), seal.open(parsed, vector.key(), vector.aad()));
    // A null and an empty caller AAD are the same binding in v1.
    if (vector.aad() == null || vector.aad().length == 0) {
      assertArrayEquals(vector.plaintext(), seal.open(parsed, vector.key(), null));
      assertArrayEquals(vector.plaintext(), seal.open(parsed, vector.key(), new byte[0]));
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("vectors")
  void theKnownBytesRefuseAnyOtherBinding(Vector vector) {
    var seal = new KeynestSeal();
    SealEnvelope parsed = SealEnvelope.fromBytes(vector.envelope());
    byte[] otherKey = vector.key().clone();
    otherKey[0] ^= 0x01;
    assertThrows(IllegalArgumentException.class, () -> seal.open(parsed, otherKey, vector.aad()));
    byte[] otherAad = vector.aad() == null || vector.aad().length == 0 ? new byte[]{0} : vector.aad().clone();
    if (vector.aad() != null && vector.aad().length > 0)
      otherAad[otherAad.length - 1] ^= 0x01;
    byte[] finalAad = otherAad;
    assertThrows(IllegalArgumentException.class, () -> seal.open(parsed, vector.key(), finalAad));
    // A bound AAD is required: neither null nor empty opens it.
    if (vector.aad() != null && vector.aad().length > 0) {
      assertThrows(IllegalArgumentException.class, () -> seal.open(parsed, vector.key(), null));
      assertThrows(IllegalArgumentException.class, () -> seal.open(parsed, vector.key(), new byte[0]));
    }
    // Flip one bit in the nonce, the ciphertext (when present) and the tag.
    int nonceAt = 4 + vector.keyId().getBytes(StandardCharsets.UTF_8).length;
    List<Integer> positions = new ArrayList<>(List.of(nonceAt, vector.envelope().length - 1));
    if (vector.plaintext().length > 0)
      positions.add(nonceAt + 12);
    for (int at : positions) {
      byte[] tampered = vector.envelope().clone();
      tampered[at] ^= 0x01;
      assertFalse(java.util.Arrays.equals(tampered, vector.envelope()));
      assertThrows(IllegalArgumentException.class,
        () -> seal.open(SealEnvelope.fromBytes(tampered), vector.key(), vector.aad()), "position " + at);
    }
  }
}
