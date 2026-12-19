package dev.keynest.manager.policy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.keynest.policy.PasswordPolicy;
import dev.keynest.policy.schema.PasswordPolicyLoader;
import java.io.IOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** ADR-0030 §5 and §9 question 3: the operator's common-passwords file and the preset check that uses it. */
class CommonPasswordsTest {
  private static final String COMMON = "correcthorsebatterystaple";

  @Test
  void matchesWholeLinesIgnoringCaseAndSkipsEmptyAndOverlongLines(@TempDir Path dir) throws IOException {
    Path file = dir.resolve("common.txt");
    Files.writeString(file, "\uFEFFCorrectHorseBatteryStaple\r\n\n  \npassword1234567890\n" + "x".repeat(129)
      + "\ncorrecthorsebatterystaple\n", StandardCharsets.UTF_8);
    CommonPasswords list = CommonPasswords.read(file);

    assertThat(list.enabled()).isTrue();
    // The duplicate (by case) counts once; the 129-character line is skipped; a line of two spaces is an entry.
    assertThat(list.size()).isEqualTo(3);
    assertThat(list.skipped()).isEqualTo(1);
    assertThat(list.contains(COMMON)).isTrue();
    assertThat(list.contains("CORRECTHORSEBATTERYSTAPLE")).isTrue();
    assertThat(list.contains("PASSWORD1234567890")).isTrue();
    assertThat(list.contains("  ")).isTrue();
    assertThat(list.contains("correcthorsebatterystaple!")).isFalse();
    assertThat(list.contains("horse")).isFalse();
    assertThat(list.contains("x".repeat(129))).isFalse();
    assertThat(list.contains("")).isFalse();
    assertThat(list.contains(null)).isFalse();
  }

  @Test
  void aLineWithNoEndIsCountedAsTooLongWithoutKeepingIt(@TempDir Path dir) throws IOException {
    Path file = dir.resolve("one-line.txt");
    Files.writeString(file, COMMON + "\r\n" + "z".repeat(5_000_000), StandardCharsets.UTF_8);
    CommonPasswords list = CommonPasswords.read(file);
    assertThat(list.size()).isEqualTo(1);
    assertThat(list.skipped()).isEqualTo(1);
    assertThat(list.contains(COMMON)).isTrue();
    // 128 characters outside the Basic Multilingual Plane are 256 UTF-16 units and still fit the preset.
    Path wide = dir.resolve("wide.txt");
    String emoji = "\uD83D\uDD11".repeat(CommonPasswords.MAX_LENGTH);
    Files.writeString(wide, emoji + "\r\n" + emoji + "\uD83D\uDD11\n", StandardCharsets.UTF_8);
    CommonPasswords wideList = CommonPasswords.read(wide);
    assertThat(wideList.contains(emoji)).isTrue();
    assertThat(wideList.skipped()).isEqualTo(1);
  }

  @Test
  void noFileMeansNoList() {
    assertThat(new CommonPasswords("").enabled()).isFalse();
    assertThat(new CommonPasswords("  ").contains(COMMON)).isFalse();
    assertThat(CommonPasswords.none().size()).isZero();
  }

  @Test
  void aSetFileThatCannotBeUsedStopsTheStart(@TempDir Path dir) throws IOException {
    assertThatThrownBy(() -> new CommonPasswords(dir.resolve("missing.txt").toString()))
      .isInstanceOf(IllegalStateException.class).hasMessage("Common passwords file is missing or not a regular file");
    assertThatThrownBy(() -> CommonPasswords.read(dir))
      .hasMessage("Common passwords file is missing or not a regular file");

    Path latin1 = dir.resolve("latin1.txt");
    Files.write(latin1, new byte[]{'c', 'a', 'f', (byte) 0xE9, '\n'});
    assertThatThrownBy(() -> CommonPasswords.read(latin1)).hasMessage("Common passwords file is not UTF-8 text");

    Path empty = dir.resolve("empty.txt");
    Files.writeString(empty, "\n\r\n" + "y".repeat(129) + "\n", StandardCharsets.UTF_8);
    assertThatThrownBy(() -> CommonPasswords.read(empty))
      .hasMessage("Common passwords file has no entries of 128 characters or fewer");

    Path tooLarge = dir.resolve("too-large.txt");
    try (var sparse = new java.io.RandomAccessFile(tooLarge.toFile(), "rw")) {
      sparse.setLength(CommonPasswords.MAX_BYTES + 1);
    }
    assertThatThrownBy(() -> CommonPasswords.read(tooLarge))
      .hasMessage("Common passwords file is larger than " + CommonPasswords.MAX_BYTES + " bytes");

    Path tooMany = dir.resolve("too-many.txt");
    try (Writer out = Files.newBufferedWriter(tooMany, StandardCharsets.UTF_8)) {
      for (int i = 0; i <= CommonPasswords.MAX_ENTRIES; i++)
        out.write(Integer.toString(i, 36) + "\n");
    }
    assertThatThrownBy(() -> CommonPasswords.read(tooMany))
      .hasMessage("Common passwords file has more than " + CommonPasswords.MAX_ENTRIES + " entries");
  }

  @Test
  void aFullListLoadsAndMatches(@TempDir Path dir) throws IOException {
    Path full = dir.resolve("full.txt");
    try (Writer out = Files.newBufferedWriter(full, StandardCharsets.UTF_8)) {
      for (int i = 0; i < CommonPasswords.MAX_ENTRIES; i++)
        out.write("common-" + i + "\n");
    }
    CommonPasswords list = CommonPasswords.read(full);
    assertThat(list.size()).isEqualTo(CommonPasswords.MAX_ENTRIES);
    assertThat(list.contains("COMMON-999999")).isTrue();
    assertThat(list.contains("common-1000000")).isFalse();
  }

  @Test
  void onlyThePresetRefusesListedPasswords(@TempDir Path dir) throws IOException {
    Path file = dir.resolve("common.txt");
    Files.writeString(file, COMMON + "\n", StandardCharsets.UTF_8);
    PasswordChecks checks = new PasswordChecks(CommonPasswords.read(file));
    PasswordPolicy preset = PasswordPolicyLoader.loadLengthBlocklist().toRuntimePolicy();

    assertThat(PasswordChecks.appliesTo(preset)).isTrue();
    assertThat(checks.validate("CorrectHorseBatteryStaple", preset, null).violations())
      .containsExactly(PasswordChecks.COMMON_PASSWORD);
    assertThat(checks.validate("a different long passphrase", preset, null).valid()).isTrue();
    // Other reasons are kept beside the new one.
    assertThat(checks.validate(COMMON, preset, "horse").violations()).contains("password.contains_username",
      PasswordChecks.COMMON_PASSWORD);
    assertThat(PasswordChecks.libraryOnly().validate(COMMON, preset, null).valid()).isTrue();
    // Rules from a website replace the preset for an item, but the account's list still applies to it.
    PasswordPolicy siteRules = dev.keynest.policy.schema.PolicyRegistry.withDefaults()
      .runtime(PasswordPolicy.DEFAULT_POLICY_ID);
    assertThat(checks.validate("CorrectHorseBatteryStaple", siteRules, null, preset).violations())
      .contains(PasswordChecks.COMMON_PASSWORD);
    assertThat(checks.validate("CorrectHorseBatteryStaple", siteRules, null, null).violations())
      .doesNotContain(PasswordChecks.COMMON_PASSWORD);

    PasswordPolicy keynestDefault = dev.keynest.policy.schema.PolicyRegistry.withDefaults()
      .runtime(PasswordPolicy.DEFAULT_POLICY_ID);
    assertThat(PasswordChecks.appliesTo(keynestDefault)).isFalse();
    assertThat(checks.validate(COMMON, keynestDefault, null).violations())
      .doesNotContain(PasswordChecks.COMMON_PASSWORD);
  }
}
