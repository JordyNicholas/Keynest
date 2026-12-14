package dev.keynest.manager.vault;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.keynest.seal.KeynestSeal;
import dev.keynest.seal.SealAuthenticationException;
import dev.keynest.seal.SealFormat;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Item AAD v2 (ADR-0025 §1): known answers from the independent {@code scripts/generate-item-aad-v2-vectors.py}, and
 * the generation binding's negative evidence at the AAD level.
 */
class VaultItemAadV2Test {
  private static final HexFormat HEX = HexFormat.of();
  private static final Set<SealFormat> V2_ONLY = Set.of(SealFormat.V2);

  record Vector(String name, UUID userId, UUID itemId, String policyId, long generation, byte[] aad, byte[] key,
    String keyId, byte[] nonce, byte[] plaintext, byte[] envelope) {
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
    try (InputStream in = VaultItemAadV2Test.class.getResourceAsStream("item-aad-v2-known-answers.txt")) {
      if (in == null)
        throw new IllegalStateException("missing item-aad-v2-known-answers.txt");
      for (String line : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n")) {
        if (line.isBlank() || line.startsWith("#"))
          continue;
        String[] f = line.split("\\|", -1);
        if (f.length != 11)
          throw new IllegalStateException("malformed vector line");
        vectors.add(new Vector(f[0], UUID.fromString(f[1]), UUID.fromString(f[2]),
          new String(HEX.parseHex(f[3]), StandardCharsets.UTF_8), Long.parseLong(f[4]), HEX.parseHex(f[5]),
          HEX.parseHex(f[6]), new String(HEX.parseHex(f[7]), StandardCharsets.UTF_8), HEX.parseHex(f[8]),
          HEX.parseHex(f[9]), HEX.parseHex(f[10])));
      }
    }
    return vectors.stream();
  }

  @Test
  void theVectorSetIsPinned() throws IOException {
    assertEquals(List.of("first-generation", "typical-ids", "next-generation", "max-generation-unicode-policy-key-b"),
      vectors().map(Vector::name).toList());
  }

  @ParameterizedTest
  @MethodSource("vectors")
  void encodesTheIndependentLayout(Vector v) {
    assertArrayEquals(v.aad(), VaultItemAad.itemV2(v.userId(), v.itemId(), v.policyId(), v.generation()));
  }

  @ParameterizedTest
  @MethodSource("vectors")
  void sealsAndOpensTheIndependentEnvelope(Vector v) {
    byte[] aad = VaultItemAad.itemV2(v.userId(), v.itemId(), v.policyId(), v.generation());
    byte[] sealed = new KeynestSeal(new FixedNonce(v.nonce())).sealV2(v.plaintext(), v.key(), v.keyId(), aad).toBytes();
    assertArrayEquals(v.envelope(), sealed);
    assertArrayEquals(v.plaintext(), new KeynestSeal().open(v.envelope(), v.key(), aad, V2_ONLY));
  }

  @ParameterizedTest
  @MethodSource("vectors")
  void anotherGenerationItemOrVersionDoesNotOpen(Vector v) {
    KeynestSeal seal = new KeynestSeal();
    long other = v.generation() == Long.MAX_VALUE ? v.generation() - 1 : v.generation() + 1;
    assertThrows(SealAuthenticationException.class, () -> seal.open(v.envelope(), v.key(),
      VaultItemAad.itemV2(v.userId(), v.itemId(), v.policyId(), other), V2_ONLY));
    if (v.generation() > 1)
      assertThrows(SealAuthenticationException.class, () -> seal.open(v.envelope(), v.key(),
        VaultItemAad.itemV2(v.userId(), v.itemId(), v.policyId(), v.generation() - 1), V2_ONLY));
    UUID otherItem = new UUID(v.itemId().getMostSignificantBits(), v.itemId().getLeastSignificantBits() ^ 1);
    assertThrows(SealAuthenticationException.class, () -> seal.open(v.envelope(), v.key(),
      VaultItemAad.itemV2(v.userId(), otherItem, v.policyId(), v.generation()), V2_ONLY));
    assertThrows(SealAuthenticationException.class,
      () -> seal.open(v.envelope(), v.key(), VaultItemAad.itemV1(v.userId(), v.itemId(), v.policyId()), V2_ONLY));
  }

  @Test
  void theSameVectorWithOnlyTheGenerationChangedDiffers() throws IOException {
    Vector typical = vectors().filter(v -> v.name().equals("typical-ids")).findFirst().orElseThrow();
    Vector next = vectors().filter(v -> v.name().equals("next-generation")).findFirst().orElseThrow();
    assertFalse(Arrays.equals(typical.aad(), next.aad()));
    assertFalse(Arrays.equals(typical.envelope(), next.envelope()));
  }

  @ParameterizedTest
  @ValueSource(longs = {0, -1, Long.MIN_VALUE})
  void aGenerationBelowOneIsRefused(long generation) {
    assertThrows(IllegalArgumentException.class,
      () -> VaultItemAad.itemV2(UUID.randomUUID(), UUID.randomUUID(), "keynest.default.v1", generation));
  }
}
