package dev.keynest.manager.keyring;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The keyring backup passphrase file and ADR-0012's passphrase rules (ADR-0026 §5). */
class KeyringPassphraseTest {

  private static final String RULES = "keyring backup passphrase refused: it must be UTF-8 text of at least 15 "
    + "characters and at most 1,024 UTF-16 code units, not only whitespace (ADR-0012)";

  @TempDir
  Path temp;

  @Test
  void oneLineBreakAtTheEndIsNotPartOfThePassphraseAndNothingElseIsTrimmed() throws IOException {
    assertThat(read("  Synthetic passphrase 1  ")).isEqualTo("  Synthetic passphrase 1  ");
    assertThat(read("Synthetic passphrase 1\n")).isEqualTo("Synthetic passphrase 1");
    assertThat(read("Synthetic passphrase 1\r\n")).isEqualTo("Synthetic passphrase 1");
    assertThat(read("Synthetic passphrase 1\n\n")).isEqualTo("Synthetic passphrase 1\n");
    assertThat(read("Synthetic passphrase 1\r")).isEqualTo("Synthetic passphrase 1\r");
    assertThat(read("é".repeat(15))).isEqualTo("é".repeat(15));
    assertThat(read("🔑".repeat(15))).hasSize(30);
  }

  @Test
  void thePassphraseRulesAreChecked() {
    assertThatThrownBy(() -> read("fourteen chars")).hasMessage(RULES);
    assertThatThrownBy(() -> read(" ".repeat(20))).hasMessage(RULES);
    assertThatThrownBy(() -> read("\t  ".repeat(10))).hasMessage(RULES);
    assertThatThrownBy(() -> read("a".repeat(1025))).hasMessage(RULES);
    assertThat(passes("a".repeat(1024))).isTrue();
    // 14 code points written as 28 UTF-16 units are still too few.
    assertThatThrownBy(() -> read("🔑".repeat(14))).hasMessage(RULES);
    assertThatThrownBy(() -> KeyringPassphrase.check(("Synthetic passphrase" + '\uD800').toCharArray()))
      .hasMessage(RULES);
    assertThatThrownBy(() -> KeyringPassphrase.check(('\uDC00' + "Synthetic passphrase").toCharArray()))
      .hasMessage(RULES);
    assertThatThrownBy(() -> KeyringPassphrase.check(null)).hasMessage(RULES);
  }

  @Test
  void aFileThatIsNotUtf8OrTooLargeOrMissingIsRefusedWithoutItsContent() throws IOException {
    Path bad = temp.resolve("latin1");
    Files.write(bad, "Synthetic passphrase é".getBytes(StandardCharsets.ISO_8859_1));
    assertThatThrownBy(() -> KeyringPassphrase.read(bad)).hasMessage(RULES);
    Path large = temp.resolve("large");
    Files.writeString(large, "b".repeat(KeyringPassphrase.MAX_FILE_BYTES + 1));
    assertThatThrownBy(() -> KeyringPassphrase.read(large)).hasMessage(RULES);
    assertThatThrownBy(() -> KeyringPassphrase.read(temp.resolve("missing"))).hasMessage(
      "keyring backup passphrase refused: the file KEYNEST_KEYRING_BACKUP_PASSPHRASE_FILE names cannot be " + "read");
  }

  @Test
  void aSymbolicLinkIsFollowedAsContainerSecretsAreMountedThatWay() throws IOException {
    Path target = temp.resolve("..data-passphrase");
    Files.writeString(target, "Synthetic linked passphrase\n");
    Path link = Files.createSymbolicLink(temp.resolve("passphrase"), target);
    assertThat(new String(KeyringPassphrase.read(link))).isEqualTo("Synthetic linked passphrase");
  }

  private String read(String content) throws IOException {
    Path file = Files.createTempFile(temp, "passphrase", "");
    Files.writeString(file, content, StandardCharsets.UTF_8);
    return new String(KeyringPassphrase.read(file));
  }

  private boolean passes(String content) {
    KeyringPassphrase.check(content.toCharArray());
    return true;
  }
}
