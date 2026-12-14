package dev.keynest.manager.keyring;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class KeyringCodesTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final byte[] KEY = HEX.parseHex("20".repeat(32));
  private static final byte[] EPOCH = new byte[16];

  record Vector(String name, byte[] masterKey, KeyringCodes.Action action, String scope, byte[] epoch, long counter,
    String code) {

    @Override
    public String toString() {
      return name;
    }
  }

  @ParameterizedTest
  @MethodSource("vectors")
  void codesMatchTheIndependentGenerator(Vector vector) {
    assertThat(
      KeyringCodes.compute(vector.masterKey(), vector.action(), vector.scope(), vector.epoch(), vector.counter()))
      .isEqualTo(vector.code());
  }

  @Test
  void hkdfMatchesRfc5869() {
    // RFC 5869 test case 3 (appendix A.3), whose empty salt the codes use.
    byte[] ikm = HEX.parseHex("0b".repeat(22));
    assertThat(HEX.formatHex(KeyringCodes.hkdf(ikm, new byte[0], 42)))
      .isEqualTo("8da4e775a563c18f715f802a063c5a31b8a11f5c5ee1879ec3454e5f3c738d2d9d201395faa4b61a96c8");
    assertThatThrownBy(() -> KeyringCodes.hkdf(ikm, new byte[0], 0)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> KeyringCodes.hkdf(ikm, new byte[0], 255 * 32 + 1))
      .isInstanceOf(IllegalArgumentException.class);
    assertThat(KeyringCodes.hkdf(ikm, new byte[0], 255 * 32)).hasSize(255 * 32);
  }

  @Test
  void everyInputChangesTheCode() {
    Set<String> codes = new HashSet<>();
    for (KeyringCodes.Action action : KeyringCodes.Action.values()) {
      codes.add(KeyringCodes.compute(KEY, action, KeyringCodes.ALL, EPOCH, 0));
      codes.add(KeyringCodes.compute(KEY, action, "al", EPOCH, 0));
      codes.add(KeyringCodes.compute(KEY, action, KeyringCodes.ALL, EPOCH, 1));
      byte[] otherEpoch = EPOCH.clone();
      otherEpoch[15] = 1;
      codes.add(KeyringCodes.compute(KEY, action, KeyringCodes.ALL, otherEpoch, 0));
      byte[] otherKey = KEY.clone();
      otherKey[0] ^= 1;
      codes.add(KeyringCodes.compute(otherKey, action, KeyringCodes.ALL, EPOCH, 0));
    }
    assertThat(codes).hasSize(5 * KeyringCodes.Action.values().length);
    assertThat(codes).allSatisfy(code -> assertThat(code).matches("[A-Z2-7]{16}"));
  }

  @Test
  void badInputsAreRefused() {
    var rotate = KeyringCodes.Action.ROTATE;
    assertThatThrownBy(() -> KeyringCodes.compute(KEY, rotate, "", EPOCH, 0))
      .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> KeyringCodes.compute(KEY, rotate, "x".repeat(256), EPOCH, 0))
      .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> KeyringCodes.compute(KEY, rotate, "all", new byte[15], 0))
      .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> KeyringCodes.compute(KEY, rotate, "all", EPOCH, -1))
      .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> KeyringCodes.compute(null, rotate, "all", EPOCH, 0))
      .isInstanceOf(NullPointerException.class);
    assertThat(KeyringCodes.compute(KEY, rotate, "x".repeat(255), EPOCH, Long.MAX_VALUE)).hasSize(16);
  }

  @Test
  void matchingIgnoresCaseAndSurroundingSpaceOnly() {
    String code = KeyringCodes.compute(KEY, KeyringCodes.Action.ROTATE, KeyringCodes.ALL, EPOCH, 0);

    assertThat(KeyringCodes.matches(code, code)).isTrue();
    assertThat(KeyringCodes.matches(code, "  " + code.toLowerCase() + "\n")).isTrue();
    assertThat(KeyringCodes.matches(code, code.substring(1))).isFalse();
    assertThat(KeyringCodes.matches(code, code + "A")).isFalse();
    assertThat(KeyringCodes.matches(code, code.substring(0, 8) + " " + code.substring(8))).isFalse();
    assertThat(KeyringCodes.matches(code, null)).isFalse();
    assertThat(KeyringCodes.matches(code, KeyringCodes.REQUEST)).isFalse();
    char last = code.charAt(15);
    assertThat(KeyringCodes.matches(code, code.substring(0, 15) + (last == 'A' ? 'B' : 'A'))).isFalse();
  }

  @Test
  void onlySixteenBase32CharactersHaveTheFormOfACode() {
    assertThat(KeyringCodes.isCode("ABCDEFGHIJKLMNOP")).isTrue();
    assertThat(KeyringCodes.isCode(" abcdefghijklmn27 ")).isTrue();
    assertThat(KeyringCodes.isCode("ABCDEFGHIJKLMNO")).isFalse();
    assertThat(KeyringCodes.isCode("ABCDEFGHIJKLMNO1")).isFalse();
    assertThat(KeyringCodes.isCode("ABCDEFGHIJKLMNO8")).isFalse();
    assertThat(KeyringCodes.isCode("ABCDEFGHIJKLMNOPQ")).isFalse();
    assertThat(KeyringCodes.isCode("request")).isFalse();
    assertThat(KeyringCodes.isCode(null)).isFalse();
  }

  @Test
  void actionsHaveTheAdrLabels() {
    assertThat(Stream.of(KeyringCodes.Action.values()).map(KeyringCodes.Action::label)).containsExactly(
      "keynest-keyring/v1/rotate", "keynest-keyring/v1/rotate-unbacked", "keynest-keyring/v1/backup-confirmed",
      "keynest-keyring/v1/rotate-data-keys", "keynest-keyring/v1/compromise", "keynest-keyring/v1/restore",
      "keynest-keyring/v1/unlock-change");
  }

  static Stream<Vector> vectors() throws IOException {
    List<Vector> vectors = new ArrayList<>();
    try (InputStream in = KeyringCodesTest.class.getResourceAsStream("keyring-code-known-answers.txt")) {
      if (in == null)
        throw new IllegalStateException("missing keyring-code-known-answers.txt");
      for (String line : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n")) {
        if (line.isBlank() || line.startsWith("#"))
          continue;
        String[] f = line.split("\\|", -1);
        if (f.length != 7)
          throw new IllegalStateException("malformed vector line");
        KeyringCodes.Action action = Stream.of(KeyringCodes.Action.values()).filter(a -> a.id().equals(f[2]))
          .findFirst().orElseThrow();
        vectors.add(new Vector(f[0], HEX.parseHex(f[1]), action, f[3], HEX.parseHex(f[4]), Long.parseLong(f[5]), f[6]));
      }
    }
    assertThat(vectors).hasSize(11);
    return vectors.stream();
  }
}
