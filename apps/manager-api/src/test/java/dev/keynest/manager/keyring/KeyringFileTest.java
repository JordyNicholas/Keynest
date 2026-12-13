package dev.keynest.manager.keyring;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class KeyringFileTest {

  private static final Instant NOW = Instant.parse("2026-12-11T20:00:00Z");
  private static final byte[] LEGACY_BYTES = HexFormat.of().parseHex("ab".repeat(32));
  private static final String MK_A = "mk:" + "0".repeat(32);
  private static final String MK_B = "mk:" + "1".repeat(32);
  private static final String MK_C = "mk:" + "2".repeat(32);

  @Test
  void generationMakesOneActiveOnePendingAndTheImportedLegacyKey() {
    KeyringFile keyring = KeyringFile.generate(new SecureRandom(), NOW,
      new KeyringFile.LegacyImport("vault-v1", LEGACY_BYTES, true));

    assertThat(keyring.keys()).extracting(MasterKey::state).containsExactly(MasterKeyState.ACTIVE,
      MasterKeyState.PENDING, MasterKeyState.LEGACY);
    assertThat(KeyringKeyIds.isMasterKeyId(keyring.active().id())).isTrue();
    assertThat(KeyringKeyIds.isMasterKeyId(keyring.pending().id())).isTrue();
    assertThat(keyring.active().id()).isNotEqualTo(keyring.pending().id());
    assertThat(keyring.active().keyCopy()).isNotEqualTo(keyring.pending().keyCopy()).hasSize(32);
    MasterKey legacy = keyring.legacy().orElseThrow();
    assertThat(legacy.id()).isEqualTo("vault-v1");
    assertThat(legacy.keyCopy()).isEqualTo(LEGACY_BYTES);
    assertThat(legacy.demo()).isTrue();
    assertThat(keyring.containsDemoKey()).isTrue();
    assertThat(keyring.active().demo()).isFalse();
    assertThat(keyring.keys()).allSatisfy(key -> assertThat(key.createdAt()).isEqualTo(NOW));
    assertThat(keyring.counter()).isZero();
    assertThat(keyring.lastBackup()).isEmpty();
    assertThat(keyring.epoch()).hasSize(16);
  }

  @Test
  void generationWithoutALegacyKeyHasNone() {
    KeyringFile keyring = KeyringFile.generate(new SecureRandom(), NOW, null);

    assertThat(keyring.keys()).hasSize(2);
    assertThat(keyring.legacy()).isEmpty();
    assertThat(keyring.containsDemoKey()).isFalse();
  }

  @Test
  void eachGenerationHasFreshKeysAndEpoch() {
    KeyringFile one = KeyringFile.generate(new SecureRandom(), NOW, null);
    KeyringFile two = KeyringFile.generate(new SecureRandom(), NOW, null);

    assertThat(one.epoch()).isNotEqualTo(two.epoch());
    assertThat(one.active().id()).isNotEqualTo(two.active().id());
    assertThat(one.active().keyCopy()).isNotEqualTo(two.active().keyCopy());
  }

  @Test
  void encodingRoundTripsEveryField() {
    KeyringFile original = new KeyringFile(bytes(16, 7), 42, Instant.ofEpochMilli(1_700_000_000_123L),
      List.of(key(MK_A, MasterKeyState.ACTIVE, false, true), key(MK_B, MasterKeyState.PENDING, false, true),
        key(MK_C, MasterKeyState.RETIRED, false, false), key("vault-v1 é", MasterKeyState.LEGACY, true, true)));

    KeyringFile decoded = KeyringFile.decode(original.encode());

    assertThat(decoded.epoch()).isEqualTo(bytes(16, 7));
    assertThat(decoded.counter()).isEqualTo(42);
    assertThat(decoded.lastBackup()).contains(Instant.ofEpochMilli(1_700_000_000_123L));
    assertThat(decoded.keys())
      .extracting(MasterKey::id, MasterKey::state, MasterKey::demo, MasterKey::hasKeyBytes, MasterKey::createdAt)
      .containsExactlyElementsOf(original.keys().stream().map(key -> org.assertj.core.groups.Tuple.tuple(key.id(),
        key.state(), key.demo(), key.hasKeyBytes(), key.createdAt())).toList());
    assertThat(decoded.active().keyCopy()).isEqualTo(original.active().keyCopy());
    assertThat(decoded.legacy().orElseThrow().keyCopy()).isEqualTo(original.legacy().orElseThrow().keyCopy());
    assertThat(decoded.encode()).isEqualTo(original.encode());
  }

  @Test
  void theFileLayoutIsStable() {
    Instant since = NOW.plusSeconds(60);
    KeyringFile keyring = new KeyringFile(bytes(16, 1), 3, null,
      List.of(new MasterKey(MK_A, MasterKeyState.ACTIVE, false, NOW, since, keyBytes(MK_A)),
        key(MK_B, MasterKeyState.PENDING, false, true)));

    byte[] file = keyring.encode();

    ByteArrayOutputStream body = new ByteArrayOutputStream();
    body.writeBytes("KNKEYRNG".getBytes(StandardCharsets.US_ASCII));
    body.write(2);
    body.write(0);
    body.writeBytes(bytes(16, 1));
    body.writeBytes(ByteBuffer.allocate(8).putLong(3).array());
    body.writeBytes(ByteBuffer.allocate(8).putLong(-1).array());
    body.writeBytes(new byte[]{0, 2});
    for (var entry : List.of(List.of(MK_A, 2, since), List.of(MK_B, 1, NOW))) {
      String id = (String) entry.get(0);
      body.write(id.length());
      body.writeBytes(id.getBytes(StandardCharsets.US_ASCII));
      body.write((Integer) entry.get(1));
      body.write(0);
      body.writeBytes(ByteBuffer.allocate(8).putLong(NOW.toEpochMilli()).array());
      body.writeBytes(ByteBuffer.allocate(8).putLong(((Instant) entry.get(2)).toEpochMilli()).array());
      body.write(32);
      body.writeBytes(keyBytes(id));
    }
    assertThat(file).isEqualTo(withChecksum(body.toByteArray()));
  }

  @Test
  void versionOneFilesAreReadWithSinceEqualToCreatedAtAndRewrittenAsVersionTwo() {
    byte[] versionOne = file(bytes(16, 4), 5, NOW.minusSeconds(10).toEpochMilli(), standardKeys());

    KeyringFile decoded = KeyringFile.decode(versionOne);

    assertThat(decoded.keys()).allSatisfy(key -> assertThat(key.since()).isEqualTo(NOW));
    assertThat(decoded.counter()).isEqualTo(5);
    assertThat(decoded.lastBackup()).contains(NOW.minusSeconds(10));
    byte[] rewritten = decoded.encode();
    assertThat(rewritten[8]).isEqualTo((byte) 2);
    assertThat(rewritten).hasSize(versionOne.length + 2 * 8);
    assertThat(KeyringFile.decode(rewritten).encode()).isEqualTo(rewritten);
  }

  @Test
  void aVersionOneFileWithTheCompromiseMarkIsMalformed() {
    // Format version 1 predates the mark, so no version 1 writer sets it.
    assertMalformed(file(bytes(16, 4), 5, -1, List.of(raw(MK_A, 2, 0, 32), raw(MK_B, 1, 0, 32), raw(MK_C, 3, 2, 32))));
  }

  @Test
  void rotationActivatesThePendingKeyRetiresTheActiveOneAndCountsTheOperation() {
    KeyringFile keyring = sample();
    Instant later = NOW.plusSeconds(3600);

    KeyringFile rotated = keyring.rotated(new SecureRandom(), later);

    assertThat(rotated.active().id()).isEqualTo(MK_B);
    assertThat(rotated.active().keyCopy()).isEqualTo(keyBytes(MK_B));
    assertThat(rotated.active().since()).isEqualTo(later);
    assertThat(rotated.active().createdAt()).isEqualTo(NOW);
    MasterKey retiring = rotated.keys().stream().filter(key -> key.id().equals(MK_A)).findFirst().orElseThrow();
    assertThat(retiring.state()).isEqualTo(MasterKeyState.RETIRING);
    assertThat(retiring.since()).isEqualTo(later);
    assertThat(retiring.keyCopy()).isEqualTo(keyBytes(MK_A));
    assertThat(rotated.pending().id()).isNotIn(MK_A, MK_B);
    assertThat(KeyringKeyIds.isMasterKeyId(rotated.pending().id())).isTrue();
    assertThat(rotated.pending().createdAt()).isEqualTo(later);
    assertThat(rotated.legacy().orElseThrow().since()).isEqualTo(NOW);
    assertThat(rotated.counter()).isEqualTo(keyring.counter() + 1);
    assertThat(rotated.epoch()).isEqualTo(keyring.epoch());
    assertThat(rotated.lastBackup()).isEqualTo(keyring.lastBackup());
    assertThat(keyring.active().id()).isEqualTo(MK_A);
    assertThat(KeyringFile.decode(rotated.encode()).encode()).isEqualTo(rotated.encode());
  }

  @Test
  void theBackupCoversThePendingKeyOnlyWhenConfirmedAfterItWasGenerated() {
    KeyringFile keyring = sample();
    assertThat(keyring.pendingKeyBackedUp()).isFalse();

    assertThat(keyring.backupConfirmed(NOW).pendingKeyBackedUp()).as("same instant as the pending key").isFalse();
    KeyringFile confirmed = keyring.backupConfirmed(NOW.plusMillis(1));
    assertThat(confirmed.pendingKeyBackedUp()).isTrue();
    assertThat(confirmed.lastBackup()).contains(NOW.plusMillis(1));
    assertThat(confirmed.counter()).isEqualTo(keyring.counter() + 1);
    assertThat(confirmed.epoch()).isEqualTo(keyring.epoch());

    KeyringFile rotated = confirmed.rotated(new SecureRandom(), NOW.plusMillis(1));
    assertThat(rotated.pendingKeyBackedUp()).isFalse();
    assertThat(confirmed.backupConfirmed(NOW.minusSeconds(1)).pendingKeyBackedUp()).isFalse();
  }

  @Test
  void aClockThatWentBackNeverMakesAnEarlierBackupCoverTheNextPendingKey() {
    KeyringFile confirmed = sample().backupConfirmed(NOW.plusSeconds(600));
    assertThat(confirmed.pendingKeyBackedUp()).isTrue();

    // The clock went back ten minutes between the confirmation and the rotation.
    KeyringFile rotated = confirmed.rotated(new SecureRandom(), NOW.plusSeconds(1));

    assertThat(rotated.pending().createdAt()).isEqualTo(NOW.plusSeconds(1));
    assertThat(rotated.pending().since()).isEqualTo(NOW.plusSeconds(600).plusMillis(1));
    assertThat(rotated.pendingKeyBackedUp()).as("the backup was taken before this pending key existed").isFalse();
    assertThat(KeyringFile.decode(rotated.encode()).pendingKeyBackedUp()).isFalse();
  }

  @Test
  void housekeepingChangesCountNoOperation() {
    KeyringFile keyring = sample();

    KeyringFile changed = keyring.withKeys(List.of(key(MK_A, MasterKeyState.ACTIVE, false, true),
      key(MK_B, MasterKeyState.PENDING, false, true), key(MK_C, MasterKeyState.RETIRED, false, false)));

    assertThat(changed.counter()).isEqualTo(keyring.counter());
    assertThat(changed.keys()).extracting(MasterKey::id).containsExactly(MK_A, MK_B, MK_C);
    MasterKey extra = key(MK_C, MasterKeyState.ACTIVE, false, true);
    List<MasterKey> invalid = List.of(key(MK_A, MasterKeyState.ACTIVE, false, true), extra);
    assertThatThrownBy(() -> keyring.withKeys(invalid)).isInstanceOf(IllegalArgumentException.class);
    assertThat(extra.keyBytesForEncoding()).containsOnly(0);
  }

  @Test
  void anyChangedByteIsRefusedAndNeverAccepted() {
    byte[] file = sample().encode();
    for (int i = 0; i < file.length; i++) {
      byte[] changed = file.clone();
      changed[i] ^= 0x01;
      assertThatThrownBy(() -> KeyringFile.decode(changed)).isInstanceOf(KeyringFileException.class)
        .extracting(e -> ((KeyringFileException) e).reason())
        .isIn(KeyringFileException.Reason.BAD_CHECKSUM, KeyringFileException.Reason.NOT_A_KEYRING);
    }
    byte[] body = file.clone();
    body[40] ^= 0x01;
    assertThatThrownBy(() -> KeyringFile.decode(body)).isInstanceOf(KeyringFileException.class)
      .hasMessage("keyring file refused: the checksum does not match; restore the keyring backup");
  }

  @Test
  void truncatedOrExtendedFilesAreRefused() {
    byte[] file = sample().encode();
    for (int length = 0; length < file.length; length++) {
      byte[] truncated = Arrays.copyOf(file, length);
      assertThatThrownBy(() -> KeyringFile.decode(truncated)).isInstanceOf(KeyringFileException.class);
    }
    byte[] extended = Arrays.copyOf(file, file.length + 1);
    assertThatThrownBy(() -> KeyringFile.decode(extended)).isInstanceOf(KeyringFileException.class);
    assertThatThrownBy(() -> KeyringFile.decode(new byte[KeyringFile.MAX_FILE_BYTES + 1]))
      .isInstanceOf(KeyringFileException.class).extracting(e -> ((KeyringFileException) e).reason())
      .isEqualTo(KeyringFileException.Reason.MALFORMED);
  }

  @Test
  void otherVersionsModesAndMagicAreNotKeyrings() {
    byte[] body = stripChecksum(sample().encode());
    for (int index : new int[]{0, 7, 8, 9}) {
      byte[] changed = body.clone();
      changed[index] = (byte) (index == 9 ? 1 : changed[index] + 1);
      assertThatThrownBy(() -> KeyringFile.decode(withChecksum(changed))).isInstanceOf(KeyringFileException.class)
        .hasMessage("keyring file refused: it is not a keyring file of a supported version");
    }
  }

  @Test
  void trailingBytesWithAValidChecksumAreMalformed() {
    byte[] body = stripChecksum(sample().encode());
    byte[] trailing = Arrays.copyOf(body, body.length + 1);

    assertMalformed(withChecksum(trailing));
  }

  @Test
  void structuralErrorsWithAValidChecksumAreMalformed() {
    assertMalformed(file(bytes(16, 0), 0, -1, List.of()));
    assertMalformed(file(bytes(16, 0), -1, -1, standardKeys()));
    assertMalformed(file(bytes(16, 0), 0, -2, standardKeys()));
    assertMalformed(file(bytes(16, 0), 0, -1, List.of(raw(MK_A, 2, 0, 32), raw(MK_B, 9, 0, 32))));
    assertMalformed(file(bytes(16, 0), 0, -1, List.of(raw(MK_A, 2, 4, 32), raw(MK_B, 1, 0, 32))));
    assertMalformed(file(bytes(16, 0), 0, -1, List.of(raw(MK_A, 2, 0, 16), raw(MK_B, 1, 0, 32))));
    assertMalformed(file(bytes(16, 0), 0, -1, List.of(raw("", 2, 0, 32), raw(MK_B, 1, 0, 32))));
    RawKey badUtf8 = new RawKey(new byte[]{(byte) 0xc3, 0x28}, 5, 0, 32);
    assertMalformed(file(bytes(16, 0), 0, -1, List.of(raw(MK_A, 2, 0, 32), raw(MK_B, 1, 0, 32), badUtf8)));
    List<RawKey> tooMany = new ArrayList<>(standardKeys());
    for (int i = 0; i < KeyringFile.MAX_KEYS - 1; i++)
      tooMany.add(raw("mk:" + String.format("%032x", 100 + i), 4, 0, 0));
    assertMalformed(file(bytes(16, 0), 0, -1, tooMany));
  }

  @Test
  void keyringRulesAreEnforced() {
    assertInvalid(List.of(raw(MK_A, 2, 0, 32)));
    assertInvalid(List.of(raw(MK_B, 1, 0, 32)));
    assertInvalid(List.of(raw(MK_A, 2, 0, 32), raw(MK_B, 1, 0, 32), raw(MK_C, 1, 0, 32)));
    assertInvalid(List.of(raw(MK_A, 2, 0, 32), raw(MK_B, 1, 0, 32), raw(MK_C, 2, 0, 32)));
    assertInvalid(List.of(raw(MK_A, 2, 0, 32), raw(MK_B, 1, 0, 32), raw("one", 5, 0, 32), raw("two", 5, 0, 32)));
    assertInvalid(List.of(raw(MK_A, 2, 0, 32), raw(MK_A, 1, 0, 32)));
    assertInvalid(List.of(raw("mk:ABC", 2, 0, 32), raw(MK_B, 1, 0, 32)));
    assertInvalid(List.of(raw("vault-v1", 2, 0, 32), raw(MK_B, 1, 0, 32)));
    assertInvalid(List.of(raw(MK_A, 2, 0, 32), raw(MK_B, 1, 0, 32), raw("mk:legacy", 5, 0, 32)));
    assertInvalid(List.of(raw(MK_A, 2, 0, 32), raw(MK_B, 1, 0, 32), raw("dk:legacy", 5, 0, 32)));
    assertInvalid(List.of(raw(MK_A, 2, 0, 32), raw(MK_B, 1, 0, 32), raw("nul\0id", 5, 0, 32)));
    assertInvalid(List.of(raw(MK_A, 2, 1, 32), raw(MK_B, 1, 0, 32)));
    assertInvalid(List.of(raw(MK_A, 2, 0, 32), raw(MK_B, 1, 0, 0)));
    assertInvalid(List.of(raw(MK_A, 2, 0, 32), raw(MK_B, 1, 0, 32), raw("vault-v1", 5, 0, 0)));
    assertInvalid(List.of(raw(MK_A, 2, 0, 32), raw(MK_B, 1, 0, 32), raw("dk:" + "0".repeat(32), 4, 0, 0)));
    // The compromise mark (flag 2) is allowed only on a retiring key that still has its bytes.
    assertInvalid(List.of(raw(MK_A, 2, 2, 32), raw(MK_B, 1, 0, 32)));
    assertInvalid(List.of(raw(MK_A, 2, 0, 32), raw(MK_B, 1, 2, 32)));
    assertInvalid(List.of(raw(MK_A, 2, 0, 32), raw(MK_B, 1, 0, 32), raw(MK_C, 4, 2, 32)));
    assertInvalid(List.of(raw(MK_A, 2, 0, 32), raw(MK_B, 1, 0, 32), raw(MK_C, 4, 2, 0)));
    assertInvalid(List.of(raw(MK_A, 2, 0, 32), raw(MK_B, 1, 0, 32), raw("vault-v1", 5, 2, 32)));
  }

  @Test
  void aRetiringKeyCarriesTheCompromiseMarkThroughTheFile() {
    KeyringFile keyring = KeyringFile
      .decode(file(2, bytes(16, 0), 5, -1, List.of(raw(MK_A, 2, 0, 32), raw(MK_B, 1, 0, 32), raw(MK_C, 3, 2, 32))));

    MasterKey marked = keyring.keys().get(2);
    assertThat(marked.compromised()).isTrue();
    assertThat(marked.toString()).contains("compromised");
    assertThat(keyring.active().compromised()).isFalse();
    assertThat(KeyringFile.decode(keyring.encode()).keys().get(2).compromised()).isTrue();
    // The mark stays only while the key is retiring.
    assertThat(marked.inState(MasterKeyState.RETIRING, NOW).compromised()).isTrue();
    assertThat(marked.inState(MasterKeyState.RETIRED, NOW).compromised()).isFalse();
  }

  @Test
  void theCompromiseProcedureReplacesEveryKeyInUseAndNeverReusesThePendingKey() {
    Instant backup = NOW.plusSeconds(60);
    KeyringFile keyring = new KeyringFile(bytes(16, 9), 4, backup,
      List.of(key(MK_A, MasterKeyState.ACTIVE, false, true), key(MK_B, MasterKeyState.PENDING, false, true),
        key(MK_C, MasterKeyState.RETIRING, false, true), key("vault-v1", MasterKeyState.LEGACY, true, true),
        key("mk:" + "3".repeat(32), MasterKeyState.RETIRED, false, true)));

    // The clock is behind the last confirmed backup.
    KeyringFile replaced = keyring.afterCompromise(new SecureRandom(), NOW.plusSeconds(30));

    assertThat(replaced.counter()).isEqualTo(5);
    assertThat(replaced.epoch()).isEqualTo(keyring.epoch());
    assertThat(replaced.lastBackup()).contains(backup);
    assertThat(replaced.keys()).hasSize(7);
    assertThat(replaced.active().id()).isNotIn(MK_A, MK_B, MK_C);
    assertThat(replaced.pending().id()).isNotIn(MK_A, MK_B, MK_C, replaced.active().id());
    assertThat(replaced.active().keyEquals(keyBytes(MK_A))).isFalse();
    assertThat(replaced.keys()).filteredOn(MasterKey::compromised).extracting(MasterKey::id)
      .containsExactlyInAnyOrder(MK_A, MK_B, MK_C);
    assertThat(replaced.keys()).filteredOn(MasterKey::compromised)
      .allSatisfy(key -> assertThat(key.state()).isEqualTo(MasterKeyState.RETIRING));
    assertThat(replaced.keys()).filteredOn(key -> key.id().equals(MK_C)).singleElement()
      .satisfies(key -> assertThat(key.since()).as("an earlier retirement keeps its date").isEqualTo(NOW));
    assertThat(replaced.keys()).filteredOn(key -> key.id().equals(MK_A)).singleElement()
      .satisfies(key -> assertThat(key.since()).isEqualTo(NOW.plusSeconds(30)));
    assertThat(replaced.legacy()).isPresent();
    assertThat(replaced.legacy().orElseThrow().compromised()).isFalse();
    // A confirmed backup made before the procedure never holds the new pending key.
    assertThat(replaced.pendingKeyBackedUp()).isFalse();
    assertThat(KeyringFile.decode(replaced.encode()).keys()).filteredOn(MasterKey::compromised).hasSize(3);
    keyring.destroy();
    replaced.destroy();
  }

  @Test
  void retiredKeysMayBeFormerLegacyKeysWithoutBytesAndKeepTheirDemoMark() {
    KeyringFile keyring = KeyringFile.decode(file(bytes(16, 0), 5, -1,
      List.of(raw(MK_A, 2, 0, 32), raw(MK_B, 1, 0, 32), raw("vault-v1", 4, 1, 0), raw(MK_C, 3, 0, 32))));

    assertThat(keyring.keys()).extracting(MasterKey::state).containsExactly(MasterKeyState.ACTIVE,
      MasterKeyState.PENDING, MasterKeyState.RETIRED, MasterKeyState.RETIRING);
    assertThat(keyring.legacy()).isEmpty();
    assertThat(keyring.containsDemoKey()).isTrue();
    MasterKey retired = keyring.keys().get(2);
    assertThat(retired.hasKeyBytes()).isFalse();
    assertThatThrownBy(retired::keyCopy).isInstanceOf(IllegalStateException.class);
  }

  @Test
  void keyBytesAreCopiedAndNeverPrinted() {
    KeyringFile keyring = sample();
    byte[] copy = keyring.active().keyCopy();
    Arrays.fill(copy, (byte) 0);

    assertThat(keyring.active().keyCopy()).isEqualTo(keyBytes(MK_A));
    String text = keyring.keys().toString();
    assertThat(text).contains(MK_A).doesNotContain(HexFormat.of().formatHex(keyBytes(MK_A)));
    assertThat(keyring.legacy().orElseThrow().toString()).contains("demo");
  }

  @Test
  void destroyClearsHeldKeyBytes() {
    KeyringFile keyring = sample();
    keyring.destroy();

    assertThat(keyring.active().keyCopy()).containsOnly(0);
  }

  @Test
  void refusalsCarryNoStackTraceOrCause() {
    KeyringFileException refusal = new KeyringFileException(KeyringFileException.Reason.INVALID);

    assertThat(refusal.getStackTrace()).isEmpty();
    assertThat(refusal.getCause()).isNull();
    assertThat(refusal).hasMessage("keyring file refused: its keys break the keyring rules");
  }

  @Test
  void legacyKeyIdsFollowTheSealV2Rules() {
    assertThat(KeyringFile.validLegacyKeyId("vault-v1")).isTrue();
    assertThat(KeyringFile.validLegacyKeyId("x".repeat(255))).isTrue();
    assertThat(KeyringFile.validLegacyKeyId("é".repeat(128))).isFalse();
    assertThat(KeyringFile.validLegacyKeyId("x".repeat(256))).isFalse();
    assertThat(KeyringFile.validLegacyKeyId("")).isFalse();
    assertThat(KeyringFile.validLegacyKeyId(null)).isFalse();
    assertThat(KeyringFile.validLegacyKeyId("bad\uD800")).isFalse();
    assertThat(KeyringFile.validLegacyKeyId("mk:x")).isFalse();
    assertThat(KeyringFile.validLegacyKeyId("dk:x")).isFalse();
  }

  private static KeyringFile sample() {
    return new KeyringFile(bytes(16, 9), 1, null, List.of(key(MK_A, MasterKeyState.ACTIVE, false, true),
      key(MK_B, MasterKeyState.PENDING, false, true), key("vault-v1", MasterKeyState.LEGACY, true, true)));
  }

  private static List<RawKey> standardKeys() {
    return List.of(raw(MK_A, 2, 0, 32), raw(MK_B, 1, 0, 32));
  }

  private static void assertMalformed(byte[] file) {
    assertThatThrownBy(() -> KeyringFile.decode(file)).isInstanceOf(KeyringFileException.class)
      .extracting(e -> ((KeyringFileException) e).reason()).isEqualTo(KeyringFileException.Reason.MALFORMED);
  }

  private static void assertInvalid(List<RawKey> keys) {
    byte[] file = file(2, bytes(16, 0), 0, -1, keys);
    assertThatThrownBy(() -> KeyringFile.decode(file)).isInstanceOf(KeyringFileException.class)
      .extracting(e -> ((KeyringFileException) e).reason()).isEqualTo(KeyringFileException.Reason.INVALID);
  }

  private record RawKey(byte[] id, int state, int flags, int keyLength) {
  }

  private static RawKey raw(String id, int state, int flags, int keyLength) {
    return new RawKey(id.getBytes(StandardCharsets.UTF_8), state, flags, keyLength);
  }

  /** A format version 1 file, which has no per-key retirement date. */
  private static byte[] file(byte[] epoch, long counter, long backup, List<RawKey> keys) {
    return file(1, epoch, counter, backup, keys);
  }

  private static byte[] file(int version, byte[] epoch, long counter, long backup, List<RawKey> keys) {
    ByteArrayOutputStream body = new ByteArrayOutputStream();
    body.writeBytes("KNKEYRNG".getBytes(StandardCharsets.US_ASCII));
    body.write(version);
    body.write(0);
    body.writeBytes(epoch);
    body.writeBytes(ByteBuffer.allocate(8).putLong(counter).array());
    body.writeBytes(ByteBuffer.allocate(8).putLong(backup).array());
    body.writeBytes(ByteBuffer.allocate(2).putShort((short) keys.size()).array());
    for (RawKey key : keys) {
      body.write(key.id().length);
      body.writeBytes(key.id());
      body.write(key.state());
      body.write(key.flags());
      body.writeBytes(ByteBuffer.allocate(8).putLong(NOW.toEpochMilli()).array());
      if (version > 1)
        body.writeBytes(ByteBuffer.allocate(8).putLong(NOW.toEpochMilli()).array());
      body.write(key.keyLength());
      body.writeBytes(new byte[key.keyLength()]);
    }
    return withChecksum(body.toByteArray());
  }

  private static MasterKey key(String id, MasterKeyState state, boolean demo, boolean withBytes) {
    return new MasterKey(id, state, demo, NOW, withBytes ? keyBytes(id) : null);
  }

  private static byte[] keyBytes(String id) {
    byte[] key = new byte[32];
    Arrays.fill(key, (byte) id.hashCode());
    key[0] = 1;
    return key;
  }

  private static byte[] bytes(int length, int value) {
    byte[] bytes = new byte[length];
    Arrays.fill(bytes, (byte) value);
    return bytes;
  }

  private static byte[] stripChecksum(byte[] file) {
    return Arrays.copyOf(file, file.length - 32);
  }

  private static byte[] withChecksum(byte[] body) {
    try {
      byte[] file = Arrays.copyOf(body, body.length + 32);
      System.arraycopy(MessageDigest.getInstance("SHA-256").digest(body), 0, file, body.length, 32);
      return file;
    } catch (Exception e) {
      throw new AssertionError(e);
    }
  }
}
