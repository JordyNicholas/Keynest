package dev.keynest.manager.anchor;

import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AnchorRecordCodecTest {

  private static final String KEY = "mk:" + "0123456789abcdef".repeat(2);
  private static final UUID ITEM_1 = UUID.fromString("10000000-0000-4000-8000-000000000001");
  private static final UUID ITEM_2 = UUID.fromString("10000000-0000-4000-8000-000000000002");

  @Test
  void everyKindRoundTrips() {
    AnchorRecord[] records = {
      new AnchorRecord.Snapshot(KEY, Map.of(ITEM_2, AnchorLogTest.item(2, 2), ITEM_1, AnchorLogTest.item(1, 1)),
        Map.of(ITEM_1, AnchorChange.removal(), ITEM_2, AnchorChange.to(AnchorLogTest.item(3, 3)))),
      new AnchorRecord.Snapshot(KEY, Map.of(), Map.of()), new AnchorRecord.Pending(ITEM_1, AnchorLogTest.item(9, 4)),
      new AnchorRecord.Delete(ITEM_1), new AnchorRecord.Commit(ITEM_2), new AnchorRecord.Abort(ITEM_1)};
    for (AnchorRecord record : records) {
      AnchorRecordCodec.Decoded decoded = AnchorRecordCodec.decode(AnchorRecordCodec.encode(42, record));
      assertThat(decoded.sequence()).isEqualTo(42);
      assertThat(decoded.record()).isEqualTo(record);
    }
  }

  @Test
  void aPendingRecordHasAFixedLayout() {
    byte[] body = AnchorRecordCodec.encode(7, new AnchorRecord.Pending(ITEM_1, AnchorLogTest.item(5, 1)));

    assertThat(HexFormat.of().formatHex(body, 0, 2 + 8 + 16 + 8))
      .isEqualTo("0102" + "0000000000000007" + "1000000000004000" + "8000000000000001" + "0000000000000005");
    assertThat(body).hasSize(2 + 8 + 16 + 8 + 64);
  }

  @Test
  void nonCanonicalBodiesAreMalformed() {
    byte[] commit = AnchorRecordCodec.encode(1, new AnchorRecord.Commit(ITEM_1));
    assertMalformed(Arrays.copyOf(commit, commit.length + 1));
    assertMalformed(Arrays.copyOf(commit, commit.length - 1));
    byte[] wrongVersion = commit.clone();
    wrongVersion[0] = 2;
    assertMalformed(wrongVersion);
    byte[] unknownKind = commit.clone();
    unknownKind[1] = 9;
    assertMalformed(unknownKind);
    byte[] negativeSequence = commit.clone();
    negativeSequence[2] = (byte) 0x80;
    assertMalformed(negativeSequence);
    byte[] pending = AnchorRecordCodec.encode(1, new AnchorRecord.Pending(ITEM_1, AnchorLogTest.item(1, 1)));
    ByteBuffer.wrap(pending).putLong(2 + 8 + 16, 0);
    assertMalformed(pending);
  }

  @Test
  void snapshotsMustBeInItemOrderAndNameAMasterKey() {
    byte[] snapshot = AnchorRecordCodec.encode(0, new AnchorRecord.Snapshot(KEY,
      Map.of(ITEM_1, AnchorLogTest.item(1, 1), ITEM_2, AnchorLogTest.item(1, 2)), Map.of()));
    int firstItem = 2 + 8 + 1 + KEY.length() + 4;
    int entry = 16 + 72;
    byte[] swapped = snapshot.clone();
    System.arraycopy(snapshot, firstItem, swapped, firstItem + entry, entry);
    System.arraycopy(snapshot, firstItem + entry, swapped, firstItem, entry);
    assertMalformed(swapped);

    byte[] wrongKey = snapshot.clone();
    wrongKey[2 + 8 + 1] = 'd';
    assertMalformed(wrongKey);

    byte[] hugeCount = snapshot.clone();
    ByteBuffer.wrap(hugeCount).putInt(firstItem - 4, Integer.MAX_VALUE);
    assertMalformed(hugeCount);
  }

  @Test
  void hkdfMatchesRfc5869TestCase1() {
    HexFormat hex = HexFormat.of();
    byte[] okm = AnchorKeys.hkdf(hex.parseHex("000102030405060708090a0b0c"), hex.parseHex("0b".repeat(22)),
      hex.parseHex("f0f1f2f3f4f5f6f7f8f9"), 42);

    assertThat(hex.formatHex(okm))
      .isEqualTo("3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865");
  }

  @Test
  void userKeysDifferPerUserAndPerMasterKey() {
    byte[] masterA = new byte[32];
    byte[] masterB = new byte[32];
    masterB[0] = 1;
    UUID userA = UUID.randomUUID();
    UUID userB = UUID.randomUUID();

    assertThat(AnchorKeys.userKey(masterA, userA)).isNotEqualTo(AnchorKeys.userKey(masterA, userB))
      .isNotEqualTo(AnchorKeys.userKey(masterB, userA)).isEqualTo(AnchorKeys.userKey(masterA, userA));
  }

  private static void assertMalformed(byte[] body) {
    assertThatThrownBy(() -> AnchorRecordCodec.decode(body)).isInstanceOfSatisfying(AnchorLogException.class,
      e -> assertThat(e.reason()).isEqualTo(AnchorLogException.Reason.MALFORMED));
  }
}
