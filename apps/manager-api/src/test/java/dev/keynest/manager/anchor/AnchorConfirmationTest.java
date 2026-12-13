package dev.keynest.manager.anchor;

import dev.keynest.manager.state.StateDirectory;
import dev.keynest.manager.state.StateDirectoryLocation;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR-0025 §4: the confirmation code matches an independent generator byte for byte, binds every part of the mismatch
 * set, and its file is written owner-only and removed.
 */
class AnchorConfirmationTest {

  private static final String KEY_ID = "mk:" + "a".repeat(32);
  private static final UUID USER = UUID.fromString("00000000-0000-4000-8000-000000000001");
  private static final UUID ITEM = UUID.fromString("10000000-0000-4000-8000-000000000001");

  @TempDir
  Path temp;

  private StateDirectory directory;

  @BeforeEach
  void open() throws IOException {
    Path state = Files.createDirectory(temp.resolve("state"),
      PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
    directory = StateDirectory.open(new StateDirectoryLocation(state, false));
  }

  @AfterEach
  void close() {
    directory.close();
  }

  @Test
  void codesMatchTheIndependentGenerator() throws IOException {
    List<String[]> vectors = vectors();
    assertThat(vectors).hasSize(8);
    for (String[] vector : vectors) {
      AnchorConfirmation.MismatchSet set = parse(vector[2]);
      assertThat(HexFormat.of().formatHex(set.encode())).as(vector[0]).isEqualTo(vector[3]);
      assertThat(confirmation(HexFormat.of().parseHex(vector[1])).code(set)).as(vector[0]).isEqualTo(vector[4]);
    }
  }

  @Test
  void everyPartOfTheSetChangesTheCode() {
    AnchorConfirmation confirmation = confirmation(key(7));
    String base = confirmation.code(set(USER, ITEM, 4, state(1, 1, 1)));
    assertThat(base).hasSize(AnchorConfirmation.CODE_LENGTH).matches("[A-Z2-7]{16}");
    assertThat(confirmation.code(set(USER, ITEM, 4, state(1, 1, 1)))).isEqualTo(base);
    assertThat(confirmation.code(set(UUID.randomUUID(), ITEM, 4, state(1, 1, 1)))).isNotEqualTo(base);
    assertThat(confirmation.code(set(USER, UUID.randomUUID(), 4, state(1, 1, 1)))).isNotEqualTo(base);
    assertThat(confirmation.code(set(USER, ITEM, 3, state(1, 1, 1)))).isNotEqualTo(base);
    assertThat(confirmation.code(set(USER, ITEM, 4, state(2, 1, 1)))).isNotEqualTo(base);
    assertThat(confirmation.code(set(USER, ITEM, 4, state(1, 2, 1)))).isNotEqualTo(base);
    assertThat(confirmation.code(set(USER, ITEM, 4, state(1, 1, 2)))).isNotEqualTo(base);
    assertThat(confirmation(key(8)).code(set(USER, ITEM, 4, state(1, 1, 1)))).isNotEqualTo(base);
    AnchorConfirmation.MismatchSet unverifiable = new AnchorConfirmation.MismatchSet();
    unverifiable.unverifiableLog(USER, new byte[32]);
    unverifiable.item(USER, ITEM, 4, state(1, 1, 1));
    assertThat(confirmation.code(unverifiable)).isNotEqualTo(base);
  }

  @Test
  void aSetIsBuiltOnceInOrder() {
    AnchorConfirmation.MismatchSet set = new AnchorConfirmation.MismatchSet();
    assertThat(set.isEmpty()).isTrue();
    assertThatThrownBy(() -> set.item(USER, ITEM, 4, state(1, 1, 1))).isInstanceOf(IllegalStateException.class);
    set.noLog(USER);
    assertThatThrownBy(() -> set.noLog(USER)).isInstanceOf(IllegalStateException.class);
    set.item(USER, ITEM, 4, state(1, 1, 1));
    assertThatThrownBy(() -> set.item(USER, ITEM, 4, state(1, 1, 1))).isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> set.item(USER, UUID.randomUUID(), 256, state(1, 1, 1)))
      .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new AnchorConfirmation.MismatchSet().unverifiableLog(USER, new byte[31]))
      .isInstanceOf(IllegalArgumentException.class);
    assertThat(set.isEmpty()).isFalse();
    assertThat(set.users()).containsExactly(USER);
  }

  @Test
  void matchingIgnoresCaseAndSpaceButNothingElse() {
    String code = confirmation(key(7)).code(set(USER, ITEM, 4, state(1, 1, 1)));
    assertThat(AnchorConfirmation.matches(code, code)).isTrue();
    assertThat(AnchorConfirmation.matches(code, "  " + code.toLowerCase(java.util.Locale.ROOT) + "\n")).isTrue();
    assertThat(AnchorConfirmation.matches(code, null)).isFalse();
    assertThat(AnchorConfirmation.matches(code, "")).isFalse();
    assertThat(AnchorConfirmation.matches(code, code.substring(1))).isFalse();
    assertThat(AnchorConfirmation.matches(code, code + "A")).isFalse();
    char last = code.charAt(code.length() - 1);
    assertThat(AnchorConfirmation.matches(code, code.substring(0, code.length() - 1) + (last == 'A' ? 'B' : 'A')))
      .isFalse();
  }

  @Test
  void theCodeFileIsOwnerOnlyReplacedAndRemoved() throws IOException {
    AnchorConfirmation confirmation = confirmation(key(7));
    String first = confirmation.code(set(USER, ITEM, 4, state(1, 1, 1)));
    Path file = confirmation.issue(first);
    assertThat(file).isEqualTo(directory.path().resolve("anchor/codes/reanchor.code"));
    assertThat(Files.readString(file)).contains("code=" + first + "\n").contains("keynest.vault.anchor.reanchor");
    assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(file))).isEqualTo("rw-------");
    assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(file.getParent()))).isEqualTo("rwx------");
    String second = confirmation.code(set(USER, ITEM, 4, state(2, 1, 1)));
    confirmation.issue(second);
    assertThat(Files.readString(file)).contains("code=" + second + "\n").doesNotContain(first);
    assertThat(file.getParent()).isDirectoryNotContaining(path -> !path.equals(file));
    confirmation.remove();
    assertThat(file).doesNotExist();
    confirmation.remove();
    assertThatThrownBy(() -> confirmation.issue("not a code")).isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void aMissingActiveKeyGivesNoCode() {
    AnchorConfirmation confirmation = new AnchorConfirmation(directory, keys(Map.of()));
    assertThatThrownBy(() -> confirmation.code(set(USER, ITEM, 4, state(1, 1, 1)))).isInstanceOfSatisfying(
      AnchorLogException.class, e -> assertThat(e.reason()).isEqualTo(AnchorLogException.Reason.UNVERIFIABLE));
  }

  private AnchorConfirmation confirmation(byte[] masterKey) {
    return new AnchorConfirmation(directory, keys(Map.of(KEY_ID, masterKey)));
  }

  private static AnchorMasterKeys keys(Map<String, byte[]> keys) {
    return new AnchorMasterKeys() {
      @Override
      public String activeKeyId() {
        return KEY_ID;
      }

      @Override
      public Optional<byte[]> keyCopy(String masterKeyId) {
        return Optional.ofNullable(keys.get(masterKeyId)).map(byte[]::clone);
      }
    };
  }

  private static byte[] key(int seed) {
    byte[] key = new byte[32];
    java.util.Arrays.fill(key, (byte) seed);
    return key;
  }

  private static AnchorItemState state(long generation, int envelope, int details) {
    byte[] e = new byte[32];
    byte[] d = new byte[32];
    e[0] = (byte) envelope;
    d[0] = (byte) details;
    return new AnchorItemState(generation, e, d);
  }

  private static AnchorConfirmation.MismatchSet set(UUID user, UUID item, int kind, AnchorItemState state) {
    AnchorConfirmation.MismatchSet set = new AnchorConfirmation.MismatchSet();
    set.noLog(user);
    set.item(user, item, kind, state);
    return set;
  }

  private static AnchorConfirmation.MismatchSet parse(String description) {
    AnchorConfirmation.MismatchSet set = new AnchorConfirmation.MismatchSet();
    HexFormat hex = HexFormat.of();
    for (String word : description.split(" ")) {
      String[] f = word.split(":");
      UUID user = UUID.fromString(f[1]);
      switch (f[0] + ":" + (f[0].equals("user") ? f[2] : "")) {
        case "user:none" -> set.noLog(user);
        case "user:log" -> set.verifiedLog(new AnchorState(user, Long.parseLong(f[3]),
          new AnchorRecord.Snapshot(KEY_ID, Map.of(), Map.of()), hex.parseHex(f[4]), 0));
        case "user:unverifiable" -> set.unverifiableLog(user, hex.parseHex(f[3]));
        case "item:" -> set.item(user, UUID.fromString(f[2]), Integer.parseInt(f[3]),
          new AnchorItemState(Long.parseLong(f[4]), hex.parseHex(f[5]), hex.parseHex(f[6])));
        default -> throw new IllegalStateException("unknown entry " + word);
      }
    }
    return set;
  }

  private static List<String[]> vectors() throws IOException {
    List<String[]> vectors = new ArrayList<>();
    try (InputStream in = AnchorConfirmationTest.class.getResourceAsStream("anchor-code-known-answers.txt")) {
      if (in == null)
        throw new IllegalStateException("missing anchor-code-known-answers.txt");
      for (String line : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n")) {
        if (line.isBlank() || line.startsWith("#"))
          continue;
        vectors.add(line.split("\\|", -1));
      }
    }
    return vectors;
  }
}
