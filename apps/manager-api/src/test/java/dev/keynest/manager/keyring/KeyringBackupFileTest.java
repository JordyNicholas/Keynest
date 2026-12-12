package dev.keynest.manager.keyring;

import dev.keynest.seal.KeynestSeal;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The keyring backup file format (ADR-0026 §5): round trip, header binding, floors and fixed refusals. */
class KeyringBackupFileTest {

  static final char[] PASSPHRASE = "Synthetic backup passphrase 42".toCharArray();

  /**
   * A fast stand-in for Argon2id that still depends on every input, so a changed salt or parameter gives another key.
   */
  static final KeyringBackupFile.KeyDerivation FAST = (passphrase, salt, memoryKiB, passes, lanes) -> {
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      digest.update(new String(passphrase).getBytes(StandardCharsets.UTF_8));
      digest.update(salt);
      digest.update(ByteBuffer.allocate(12).putInt(memoryKiB).putInt(passes).putInt(lanes).array());
      return digest.digest();
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  };

  private final KeyringBackupFile format = new KeyringBackupFile(new KeynestSeal(), FAST);

  @Test
  void aBackupOpensWithItsPassphraseAndHoldsTheWholeKeyring() {
    KeyringFile keyring = SweepFixture.keyring(5, SweepFixture.NOW,
      SweepFixture.master(MasterKeyState.RETIRED, SweepFixture.NOW));
    byte[] file = format.encode(keyring, PASSPHRASE, new SecureRandom());

    assertThat(Arrays.copyOf(file, 8)).isEqualTo("KNKEYRNG".getBytes(StandardCharsets.US_ASCII));
    ByteBuffer header = ByteBuffer.wrap(file).position(8);
    assertThat(header.get()).isEqualTo((byte) 1);
    assertThat(header.get()).isEqualTo((byte) 2);
    assertThat(header.getInt()).isEqualTo(65536);
    assertThat(header.getInt()).isEqualTo(3);
    assertThat(header.getInt()).isEqualTo(4);
    KeyringFile opened = format.decode(file, PASSPHRASE);
    assertThat(opened.encode()).isEqualTo(keyring.encode());
    assertThat(opened.pending().id()).isEqualTo(keyring.pending().id());
    // The key bytes are not in the file in the clear.
    byte[] active = keyring.active().keyCopy();
    assertThat(indexOf(file, active)).isEqualTo(-1);
  }

  @Test
  void twoBackupsOfOneKeyringUseDifferentSalts() {
    KeyringFile keyring = SweepFixture.keyring(0, null);
    byte[] a = format.encode(keyring, PASSPHRASE, new SecureRandom());
    byte[] b = format.encode(keyring, PASSPHRASE, new SecureRandom());
    assertThat(Arrays.copyOfRange(a, 22, 38)).isNotEqualTo(Arrays.copyOfRange(b, 22, 38));
  }

  @Test
  void aWrongPassphraseAndADamagedFileGiveTheSameRefusal() {
    byte[] file = format.encode(SweepFixture.keyring(0, null), PASSPHRASE, new SecureRandom());
    assertThatThrownBy(() -> format.decode(file, "Another synthetic passphrase".toCharArray()))
      .hasMessage(KeyringBackupFile.UNREADABLE);
    for (int offset = KeyringBackupFile.HEADER_BYTES; offset < file.length; offset += 7) {
      byte[] damaged = file.clone();
      damaged[offset] ^= 1;
      assertThatThrownBy(() -> format.decode(damaged, PASSPHRASE)).hasMessage(KeyringBackupFile.UNREADABLE);
    }
    assertThatThrownBy(() -> format.decode(Arrays.copyOf(file, file.length - 1), PASSPHRASE))
      .hasMessage(KeyringBackupFile.UNREADABLE);
  }

  @Test
  void theHeaderIsBoundByTheAadSoAChangedSaltOrParameterFailsToOpen() {
    byte[] file = format.encode(SweepFixture.keyring(0, null), PASSPHRASE, new SecureRandom());
    // The salt.
    byte[] salt = file.clone();
    salt[30] ^= 1;
    assertThatThrownBy(() -> format.decode(salt, PASSPHRASE)).hasMessage(KeyringBackupFile.UNREADABLE);
    // A higher, still accepted, memory, pass or lane count: the derived key and the AAD both change.
    for (int offset : new int[]{10, 14, 18}) {
      byte[] changed = file.clone();
      ByteBuffer.wrap(changed).putInt(offset, ByteBuffer.wrap(file).getInt(offset) + 1);
      assertThatThrownBy(() -> format.decode(changed, PASSPHRASE)).hasMessage(KeyringBackupFile.UNREADABLE);
    }
    // The same key with a changed AAD: a KDF that ignores the header still cannot open it.
    KeyringBackupFile ignoringParameters = new KeyringBackupFile(new KeynestSeal(),
      (passphrase, s, memory, passes, lanes) -> FAST.derive(passphrase, s, 65536, 3, 4));
    byte[] sameKey = ignoringParameters.encode(SweepFixture.keyring(0, null), PASSPHRASE, new SecureRandom());
    ByteBuffer.wrap(sameKey).putInt(10, 65537);
    assertThatThrownBy(() -> ignoringParameters.decode(sameKey, PASSPHRASE)).hasMessage(KeyringBackupFile.UNREADABLE);
  }

  @Test
  void parametersBelowTheFloorOrAboveTheCeilingAreRefusedBeforeAnyKeyDerivation() {
    byte[] file = format.encode(SweepFixture.keyring(0, null), PASSPHRASE, new SecureRandom());
    KeyringBackupFile counting = new KeyringBackupFile(new KeynestSeal(), (passphrase, salt, memory, passes, lanes) -> {
      throw new AssertionError("no key derivation for a refused header");
    });
    int[][] cases = {{10, 65535}, {14, 2}, {18, 3}, {10, 1024 * 1024 + 1}, {14, 17}, {18, 17}, {10, -1}};
    for (int[] c : cases) {
      byte[] changed = file.clone();
      ByteBuffer.wrap(changed).putInt(c[0], c[1]);
      assertThatThrownBy(() -> counting.decode(changed, PASSPHRASE)).hasMessage(KeyringBackupFile.BELOW_FLOOR);
    }
  }

  @Test
  void aBackupNeverOpensAsAKeyringFileNorTheReverse() {
    KeyringFile keyring = SweepFixture.keyring(0, null);
    byte[] backup = format.encode(keyring, PASSPHRASE, new SecureRandom());
    assertThatThrownBy(() -> KeyringFile.decode(backup)).isInstanceOf(KeyringFileException.class)
      .hasMessage("keyring file refused: it is not a keyring file of a supported version");
    assertThatThrownBy(() -> format.decode(keyring.encode(), PASSPHRASE)).hasMessage(KeyringBackupFile.NOT_A_BACKUP);
    byte[] otherVersion = backup.clone();
    otherVersion[8] = 2;
    assertThatThrownBy(() -> format.decode(otherVersion, PASSPHRASE)).hasMessage(KeyringBackupFile.NOT_A_BACKUP);
    assertThatThrownBy(() -> format.decode(new byte[10], PASSPHRASE)).hasMessage(KeyringBackupFile.NOT_A_BACKUP);
    assertThatThrownBy(() -> format.decode(new byte[KeyringBackupFile.MAX_FILE_BYTES + 1], PASSPHRASE))
      .hasMessage(KeyringBackupFile.UNREADABLE);
  }

  @Test
  void anEnvelopeUnderAnotherKeyIdIsRefused() {
    KeyringFile keyring = SweepFixture.keyring(0, null);
    byte[] salt = new byte[16];
    byte[] header = KeyringBackupFile.header(1, 2, 65536, 3, 4, salt);
    byte[] key = FAST.derive(PASSPHRASE, salt, 65536, 3, 4);
    byte[] envelope = new KeynestSeal()
      .sealV2(keyring.encode(), key, "keynest.keyring.unlock", KeyringBackupFile.aad(header)).toBytes();
    byte[] file = Arrays.copyOf(header, header.length + envelope.length);
    System.arraycopy(envelope, 0, file, header.length, envelope.length);
    assertThatThrownBy(() -> format.decode(file, PASSPHRASE)).hasMessage(KeyringBackupFile.UNREADABLE);
  }

  @Test
  void theAadIsTheLabelAVersionAndTheHeaderAfterTheMagic() {
    byte[] salt = new byte[16];
    Arrays.fill(salt, (byte) 0x5a);
    byte[] header = KeyringBackupFile.header(1, 2, 65536, 3, 4, salt);
    byte[] expected = ByteBuffer.allocate(22 + 1 + 30).put("keynest:keyring-backup".getBytes(StandardCharsets.US_ASCII))
      .put((byte) 1).put((byte) 1).put((byte) 2).putInt(65536).putInt(3).putInt(4).put(salt).array();
    assertThat(KeyringBackupFile.aad(header)).isEqualTo(expected);
  }

  @Test
  void theRealKeyDerivationRoundTrips() {
    KeyringBackupFile real = new KeyringBackupFile(new KeynestSeal(), KeyringBackupFile.ARGON2ID);
    KeyringFile keyring = SweepFixture.keyring(1, null);
    byte[] file = real.encode(keyring, PASSPHRASE, new SecureRandom());
    assertThat(real.decode(file, PASSPHRASE).encode()).isEqualTo(keyring.encode());
    assertThatThrownBy(() -> real.decode(file, "Synthetic backup passphrase 43".toCharArray()))
      .hasMessage(KeyringBackupFile.UNREADABLE);
  }

  private static int indexOf(byte[] haystack, byte[] needle) {
    for (int i = 0; i + needle.length <= haystack.length; i++)
      if (Arrays.equals(haystack, i, i + needle.length, needle, 0, needle.length))
        return i;
    return -1;
  }
}
