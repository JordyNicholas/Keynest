package dev.keynest.manager.keyring;

import dev.keynest.seal.KeynestSeal;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The keyring file in unlock mode (ADR-0026 §2): format, one key derivation, mode mismatches and fixed refusals. */
class KeyringFileCodecTest {

  private static final char[] SECRET = "Synthetic unlock secret 42 abc".toCharArray();

  private final AtomicInteger derivations = new AtomicInteger();
  private final KeyringBackupFile.KeyDerivation counting = (passphrase, salt, memoryKiB, passes, lanes) -> {
    derivations.incrementAndGet();
    return KeyringBackupFileTest.FAST.derive(passphrase, salt, memoryKiB, passes, lanes);
  };
  private final KeyringBackupFile unlock = new KeyringBackupFile(new KeynestSeal(), counting, KeyringBackupFile.UNLOCK);
  private final KeyringBackupFile backup = new KeyringBackupFile(new KeynestSeal(), KeyringBackupFileTest.FAST);

  private KeyringFileCodec codec(char[] secret) {
    return KeyringFileCodec.passphrase(unlock, secret.clone(), new SecureRandom());
  }

  @Test
  void aLockedFileRoundTripsWithOneKeyDerivationAndHoldsNoKeyInTheClear() {
    KeyringFile keyring = SweepFixture.keyring(3, SweepFixture.NOW);
    byte[] file;
    try (KeyringFileCodec writer = codec(SECRET)) {
      file = writer.encode(keyring);
      // A second write (a scheduled rotation) reuses the derived key and salt.
      byte[] again = writer.encode(keyring);
      assertThat(Arrays.copyOfRange(again, 22, 38)).isEqualTo(Arrays.copyOfRange(file, 22, 38));
      assertThat(again).isNotEqualTo(file);
    }
    assertThat(derivations).hasValue(1);
    assertThat(Arrays.copyOf(file, 8)).isEqualTo("KNKEYRNG".getBytes(StandardCharsets.US_ASCII));
    ByteBuffer header = ByteBuffer.wrap(file).position(8);
    assertThat(header.get()).isEqualTo((byte) 1);
    assertThat(header.get()).isEqualTo((byte) KeyringBackupFile.MODE_UNLOCK);
    assertThat(header.getInt()).isEqualTo(65536);
    assertThat(header.getInt()).isEqualTo(3);
    assertThat(header.getInt()).isEqualTo(4);
    byte[] active = keyring.active().keyCopy();
    assertThat(Bytes.indexOf(file, active)).isEqualTo(-1);

    try (KeyringFileCodec reader = codec(SECRET)) {
      KeyringFile opened = reader.decode(file);
      assertThat(opened.encode()).isEqualTo(keyring.encode());
      // The reader writes with the file's salt and its derived key: no second derivation.
      byte[] rewritten = reader.encode(opened);
      assertThat(Arrays.copyOfRange(rewritten, 22, 38)).isEqualTo(Arrays.copyOfRange(file, 22, 38));
      assertThat(reader.decode(rewritten).encode()).isEqualTo(keyring.encode());
    }
    assertThat(derivations).hasValue(2);
  }

  @Test
  void aWrongSecretAndADamagedFileGiveTheSameRefusal() {
    byte[] file;
    try (KeyringFileCodec writer = codec(SECRET)) {
      file = writer.encode(SweepFixture.keyring(0, null));
    }
    try (KeyringFileCodec wrong = codec("Another synthetic unlock secret".toCharArray())) {
      assertThatThrownBy(() -> wrong.decode(file)).hasMessage(KeyringBackupFile.UNLOCK_UNREADABLE);
    }
    for (int offset = KeyringBackupFile.HEADER_BYTES; offset < file.length; offset += 7) {
      byte[] damaged = file.clone();
      damaged[offset] ^= 1;
      try (KeyringFileCodec reader = codec(SECRET)) {
        assertThatThrownBy(() -> reader.decode(damaged)).hasMessage(KeyringBackupFile.UNLOCK_UNREADABLE);
      }
    }
    // The salt is in the header and bound as associated data: a changed salt derives another key.
    byte[] salted = file.clone();
    salted[30] ^= 1;
    try (KeyringFileCodec reader = codec(SECRET)) {
      assertThatThrownBy(() -> reader.decode(salted)).hasMessage(KeyringBackupFile.UNLOCK_UNREADABLE);
    }
  }

  @Test
  void parametersBelowTheFloorAreRefusedBeforeAnyKeyDerivation() {
    byte[] file;
    try (KeyringFileCodec writer = codec(SECRET)) {
      file = writer.encode(SweepFixture.keyring(0, null));
    }
    int before = derivations.get();
    byte[] weak = file.clone();
    ByteBuffer.wrap(weak).putInt(10, 1024);
    try (KeyringFileCodec reader = codec(SECRET)) {
      assertThatThrownBy(() -> reader.decode(weak)).hasMessage(KeyringBackupFile.UNLOCK_BELOW_FLOOR);
    }
    assertThat(derivations).hasValue(before);
  }

  @Test
  void eachModeRefusesTheOtherModesFileByName() {
    KeyringFile keyring = SweepFixture.keyring(0, null);
    byte[] plain = keyring.encode();
    byte[] locked;
    try (KeyringFileCodec writer = codec(SECRET)) {
      locked = writer.encode(keyring);
    }
    byte[] backupFile = backup.encode(keyring, SECRET, new SecureRandom());

    assertThatThrownBy(() -> KeyringFileCodec.plain().decode(locked)).hasMessage(KeyringFileCodec.LOCKED_FILE);
    try (KeyringFileCodec reader = codec(SECRET)) {
      assertThatThrownBy(() -> reader.decode(plain)).hasMessage(KeyringFileCodec.PLAIN_FILE);
      assertThatThrownBy(() -> reader.decode(backupFile)).hasMessage(KeyringFileCodec.BACKUP_FILE);
    }
    assertThatThrownBy(() -> KeyringFileCodec.plain().decode(backupFile)).hasMessage(KeyringFileCodec.BACKUP_FILE);
    // A backup is not an unlock file, even with the same secret: the mode byte and the key ID differ.
    byte[] relabelled = backupFile.clone();
    relabelled[9] = (byte) KeyringBackupFile.MODE_UNLOCK;
    try (KeyringFileCodec reader = codec(SECRET)) {
      assertThatThrownBy(() -> reader.decode(relabelled)).hasMessage(KeyringBackupFile.UNLOCK_UNREADABLE);
    }
    // And the backup format refuses an unlock file.
    assertThatThrownBy(() -> backup.decode(locked, SECRET)).isInstanceOf(IllegalStateException.class)
      .hasMessageStartingWith("keyring backup refused");
    assertThat(KeyringFileCodec.plain().decode(plain).encode()).isEqualTo(plain);
  }

  @Test
  void theSecretIsClearedAfterItsDerivationAndCloseClearsTheKey() {
    char[] secret = SECRET.clone();
    KeyringFileCodec codec = KeyringFileCodec.passphrase(unlock, secret, new SecureRandom());
    byte[] file = codec.encode(SweepFixture.keyring(0, null));
    assertThat(new String(secret)).isEqualTo("\0".repeat(SECRET.length));
    codec.close();
    assertThatThrownBy(() -> codec.decode(file)).hasMessage(KeyringFileCodec.CLOSED);
    assertThatThrownBy(() -> codec.encode(SweepFixture.keyring(0, null))).hasMessage(KeyringFileCodec.CLOSED);
  }

  @Test
  void aKeyThatDidNotOpenTheFileIsNeverKeptForAWrite() {
    byte[] file;
    try (KeyringFileCodec writer = codec(SECRET)) {
      file = writer.encode(SweepFixture.keyring(0, null));
    }
    try (KeyringFileCodec wrong = codec("Another synthetic unlock secret".toCharArray())) {
      assertThatThrownBy(() -> wrong.decode(file)).hasMessage(KeyringBackupFile.UNLOCK_UNREADABLE);
      // The wrong secret was used once and cleared; its key was dropped, so nothing can be written with it.
      assertThatThrownBy(() -> wrong.encode(SweepFixture.keyring(0, null)))
        .hasMessageContaining("unlock secret was already used");
    }
  }

  @Test
  void onlyTheUnlockFormatMakesAnUnlockCodec() {
    assertThatThrownBy(() -> KeyringFileCodec.passphrase(backup, SECRET.clone(), new SecureRandom()))
      .isInstanceOf(IllegalArgumentException.class);
  }

  /** A tiny search helper. */
  private static final class Bytes {
    static int indexOf(byte[] haystack, byte[] needle) {
      outer : for (int i = 0; i + needle.length <= haystack.length; i++) {
        for (int j = 0; j < needle.length; j++)
          if (haystack[i + j] != needle[j])
            continue outer;
        return i;
      }
      return -1;
    }
  }
}
