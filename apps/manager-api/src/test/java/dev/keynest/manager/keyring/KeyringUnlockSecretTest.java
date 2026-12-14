package dev.keynest.manager.keyring;

import dev.keynest.manager.config.KeyringProperties;
import dev.keynest.seal.KeynestSeal;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Where the unlock secret comes from (ADR-0026 §2): the unlock file first, then a terminal prompt, never neither. */
class KeyringUnlockSecretTest {

  private static final String SECRET = "Synthetic unlock secret typed in";

  private final KeyringBackupFile format = new KeyringBackupFile(new KeynestSeal(), KeyringBackupFileTest.FAST,
    KeyringBackupFile.UNLOCK);

  @TempDir
  Path temp;

  @Test
  void theDefaultModeNeedsNoSecretAndNeverAsks() {
    KeyringFileCodec codec = KeyringUnlockSecret.current(new KeyringProperties(), format, new SecureRandom(), () -> {
      throw new AssertionError("no prompt in the default mode");
    });
    assertThat(codec.mode()).isEqualTo(KeyringFileCodec.Mode.NONE);
  }

  @Test
  void aTypedSecretIsCheckedAndUsedWhenNoFileIsSet() {
    KeyringProperties properties = locked();
    char[] typed = SECRET.toCharArray();
    KeyringFile keyring = SweepFixture.keyring(0, null);
    byte[] file;
    try (KeyringFileCodec codec = KeyringUnlockSecret.current(properties, format, new SecureRandom(), () -> typed)) {
      assertThat(codec.mode()).isEqualTo(KeyringFileCodec.Mode.PASSPHRASE);
      file = codec.encode(keyring);
    }
    assertThat(new String(typed)).isEqualTo("\0".repeat(SECRET.length()));
    try (KeyringFileCodec reader = KeyringUnlockSecret.current(properties, format, new SecureRandom(),
      SECRET::toCharArray)) {
      assertThat(reader.decode(file).encode()).isEqualTo(keyring.encode());
    }
  }

  @Test
  void withoutATerminalOrAFileTheStartRefuses() {
    assertThatThrownBy(() -> KeyringUnlockSecret.current(locked(), format, new SecureRandom(), () -> null))
      .hasMessage(KeyringUnlockSecret.NO_SECRET);
  }

  @Test
  void aTypedSecretBelowTheRulesIsRefusedAndCleared() {
    char[] typed = "too short".toCharArray();
    assertThatThrownBy(() -> KeyringUnlockSecret.current(locked(), format, new SecureRandom(), () -> typed))
      .hasMessageStartingWith("keyring unlock secret refused: it must be UTF-8 text of at least 15");
    assertThat(new String(typed)).isEqualTo("\0".repeat(typed.length));
  }

  @Test
  void theFileWinsOverThePromptAndItsMessagesNameTheSetting() throws Exception {
    KeyringProperties properties = locked();
    properties.setUnlockFile(temp.resolve("missing").toString());
    assertThatThrownBy(() -> KeyringUnlockSecret.current(properties, format, new SecureRandom(), () -> {
      throw new AssertionError("the file is set, so no prompt");
    })).hasMessage("keyring unlock secret refused: the file KEYNEST_KEYRING_UNLOCK_FILE names cannot be read");
    Path file = Files.writeString(temp.resolve("unlock"), SECRET + "\r\n");
    properties.setUnlockFile(file.toString());
    try (KeyringFileCodec codec = KeyringUnlockSecret.current(properties, format, new SecureRandom(), () -> null)) {
      assertThat(codec.mode()).isEqualTo(KeyringFileCodec.Mode.PASSPHRASE);
    }
  }

  @Test
  void theTargetIsTheDefaultModeWithoutANewFileAndUnlockModeWithOne() throws Exception {
    KeyringProperties properties = locked();
    assertThat(KeyringUnlockSecret.target(properties, format, new SecureRandom()).mode())
      .isEqualTo(KeyringFileCodec.Mode.NONE);
    properties.setNewUnlockFile(temp.resolve("missing").toString());
    assertThatThrownBy(() -> KeyringUnlockSecret.target(properties, format, new SecureRandom()))
      .hasMessage("keyring new unlock secret refused: the file KEYNEST_KEYRING_NEW_UNLOCK_FILE names cannot be read");
    properties.setNewUnlockFile(Files.writeString(temp.resolve("new"), SECRET).toString());
    try (KeyringFileCodec codec = KeyringUnlockSecret.target(properties, format, new SecureRandom())) {
      assertThat(codec.mode()).isEqualTo(KeyringFileCodec.Mode.PASSPHRASE);
    }
  }

  private static KeyringProperties locked() {
    KeyringProperties properties = new KeyringProperties();
    properties.setUnlock(KeyringProperties.Unlock.PASSPHRASE);
    return properties;
  }
}
