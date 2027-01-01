package dev.keynest.manager.anchor;

import dev.keynest.manager.state.StateDirectory;
import dev.keynest.manager.state.StateDirectoryLocation;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AnchorLogTest {

  private static final String KEY_A = "mk:" + "a".repeat(32);
  private static final String KEY_B = "mk:" + "b".repeat(32);
  private static final UUID USER = UUID.fromString("00000000-0000-4000-8000-000000000001");
  private static final UUID OTHER_USER = UUID.fromString("00000000-0000-4000-8000-000000000002");
  private static final UUID ITEM_1 = UUID.fromString("10000000-0000-4000-8000-000000000001");
  private static final UUID ITEM_2 = UUID.fromString("10000000-0000-4000-8000-000000000002");

  @TempDir
  Path temp;

  private StateDirectory directory;
  private TestKeys keys;
  private AnchorLog log;

  @BeforeEach
  void open() throws IOException {
    Path state = Files.createDirectory(temp.resolve("state"),
      PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
    directory = StateDirectory.open(new StateDirectoryLocation(state, false));
    keys = new TestKeys(KEY_A);
    keys.put(KEY_A, 1);
    log = new AnchorLog(directory, keys);
  }

  @AfterEach
  void close() {
    directory.close();
  }

  @Test
  void aNewLogRecordsWritesAndReplaysToTheSameAnchor() throws IOException {
    AnchorState state = log.create(USER);
    log.append(state,
      List.of(new AnchorRecord.Pending(ITEM_1, item(1, 1)), new AnchorRecord.Pending(ITEM_2, item(1, 2))));
    log.append(state, List.of(new AnchorRecord.Commit(ITEM_1), new AnchorRecord.Abort(ITEM_2)));
    log.append(state, List.of(new AnchorRecord.Pending(ITEM_1, item(2, 3))));

    AnchorState loaded = log.load(USER).orElseThrow();

    assertThat(loaded.masterKeyId()).isEqualTo(KEY_A);
    assertThat(loaded.items()).isEqualTo(Map.of(ITEM_1, item(1, 1)));
    assertThat(loaded.intents()).isEqualTo(Map.of(ITEM_1, AnchorChange.to(item(2, 3))));
    assertThat(loaded.lastSequence()).isEqualTo(5);
    assertThat(loaded.recordsSinceSnapshot()).isEqualTo(5);
    assertThat(loaded.discardedTail()).isFalse();
    assertThat(log.users()).containsExactly(USER);
    assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(file(USER)))).isEqualTo("rw-------");
    assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(file(USER).getParent())))
      .isEqualTo("rwx------");
  }

  @Test
  void aDeleteRemovesTheItemOnlyWhenCommitted() {
    AnchorState state = withCommittedItem();
    log.append(state, List.of(new AnchorRecord.Delete(ITEM_1)));
    assertThat(state.item(ITEM_1)).contains(item(1, 1));
    log.append(state,
      List.of(new AnchorRecord.Abort(ITEM_1), new AnchorRecord.Delete(ITEM_1), new AnchorRecord.Commit(ITEM_1)));

    assertThat(state.item(ITEM_1)).isEmpty();
    assertThat(log.load(USER).orElseThrow().items()).isEmpty();
  }

  @Test
  void aUserWithoutALogHasNone() {
    assertThat(log.load(USER)).isEmpty();
    assertThat(log.exists(USER)).isFalse();
    assertThat(log.users()).isEmpty();
  }

  @Test
  void recordsThatDoNotFollowAreRefusedAndNothingIsWritten() throws IOException {
    AnchorState state = withCommittedItem();
    byte[] before = Files.readAllBytes(file(USER));

    assertRefused(() -> log.append(state, List.of(new AnchorRecord.Commit(ITEM_2))),
      AnchorLogException.Reason.MALFORMED);
    assertRefused(() -> log.append(state, List.of(new AnchorRecord.Delete(ITEM_2))),
      AnchorLogException.Reason.MALFORMED);
    assertRefused(
      () -> log.append(state,
        List.of(new AnchorRecord.Pending(ITEM_2, item(1, 2)), new AnchorRecord.Pending(ITEM_2, item(2, 2)))),
      AnchorLogException.Reason.MALFORMED);
    assertRefused(() -> log.append(state, List.of(new AnchorRecord.Snapshot(KEY_B, Map.of(), Map.of()))),
      AnchorLogException.Reason.MALFORMED);
    assertRefused(() -> log.append(state, List.of(new AnchorRecord.Snapshot(KEY_A, Map.of(), Map.of()))),
      AnchorLogException.Reason.MALFORMED);

    assertThat(Files.readAllBytes(file(USER))).isEqualTo(before);
    assertThat(state.intents()).isEmpty();
  }

  @Test
  void aChangedRecordIsTampering() throws IOException {
    withCommittedItem();
    byte[] bytes = Files.readAllBytes(file(USER));
    int lastBody = bytes.length - AnchorKeys.MAC_LENGTH - 1;
    bytes[lastBody] ^= 1;
    Files.write(file(USER), bytes);

    assertRefused(() -> log.load(USER), AnchorLogException.Reason.TAMPERED);
  }

  @Test
  void aChangedSnapshotIsTampering() throws IOException {
    withCommittedItem();
    byte[] bytes = Files.readAllBytes(file(USER));
    bytes[AnchorLog.HEADER_LENGTH + 4 + 2] ^= 1;
    Files.write(file(USER), bytes);

    assertRefused(() -> log.load(USER), AnchorLogException.Reason.TAMPERED);
  }

  @Test
  void aChangedMacIsTampering() throws IOException {
    withCommittedItem();
    byte[] bytes = Files.readAllBytes(file(USER));
    // Never a zero: a final frame that ends in one reads as a torn write, not as tampering.
    bytes[bytes.length - 1] = (byte) (bytes[bytes.length - 1] == 1 ? 2 : bytes[bytes.length - 1] ^ 1);
    Files.write(file(USER), bytes);

    assertRefused(() -> log.load(USER), AnchorLogException.Reason.TAMPERED);
  }

  @Test
  void anotherUsersLogIsTampering() throws IOException {
    withCommittedItem();
    Files.copy(file(USER), file(OTHER_USER));

    assertRefused(() -> log.load(OTHER_USER), AnchorLogException.Reason.TAMPERED);
  }

  @Test
  void anIncompleteFinalRecordIsIgnoredAndTheNextAppendCutsItOff() throws IOException {
    AnchorState state = withCommittedItem();
    log.append(state, List.of(new AnchorRecord.Pending(ITEM_1, item(2, 2))));
    for (int cut : new int[]{1, AnchorKeys.MAC_LENGTH, AnchorKeys.MAC_LENGTH + 5}) {
      byte[] bytes = Files.readAllBytes(file(USER));
      byte[] torn = Arrays.copyOf(bytes, bytes.length - cut);
      Files.write(file(USER), torn);

      AnchorState loaded = log.load(USER).orElseThrow();

      assertThat(loaded.discardedTail()).isTrue();
      assertThat(loaded.intents()).as("a torn pending record means the write never committed").isEmpty();
      assertThat(Files.readAllBytes(file(USER))).as("loading never writes").isEqualTo(torn);
      log.append(loaded, List.of(new AnchorRecord.Pending(ITEM_1, item(2, 2))));
      AnchorState reloaded = log.load(USER).orElseThrow();
      assertThat(reloaded.discardedTail()).isFalse();
      assertThat(reloaded.intents()).containsKey(ITEM_1);
    }
  }

  @Test
  void aTornLengthOrAZeroFilledTailIsIgnored() throws IOException {
    withCommittedItem();
    byte[] complete = Files.readAllBytes(file(USER));
    for (byte[] tail : new byte[][]{{0, 0}, {0, 0, 1}, new byte[64], new byte[4096]}) {
      byte[] withTail = Arrays.copyOf(complete, complete.length + tail.length);
      System.arraycopy(tail, 0, withTail, complete.length, tail.length);
      Files.write(file(USER), withTail);

      AnchorState loaded = log.load(USER).orElseThrow();

      assertThat(loaded.discardedTail()).isTrue();
      assertThat(loaded.items()).containsOnlyKeys(ITEM_1);
    }
  }

  @Test
  void aZeroFilledRestOfTheFinalFrameIsTorn() throws IOException {
    AnchorState state = withCommittedItem();
    byte[] complete = Files.readAllBytes(file(USER));
    log.append(state, List.of(new AnchorRecord.Pending(ITEM_2, item(1, 2))));
    byte[] withPending = Files.readAllBytes(file(USER));

    byte[] zeroAfterLength = withPending.clone();
    Arrays.fill(zeroAfterLength, complete.length + 4, zeroAfterLength.length, (byte) 0);
    byte[] zeroMac = withPending.clone();
    Arrays.fill(zeroMac, zeroMac.length - AnchorKeys.MAC_LENGTH, zeroMac.length, (byte) 0);
    byte[] zeroMacAndMore = Arrays.copyOf(zeroMac, zeroMac.length + 100);
    byte[] halfZeroMac = withPending.clone();
    Arrays.fill(halfZeroMac, halfZeroMac.length - AnchorKeys.MAC_LENGTH / 2, halfZeroMac.length, (byte) 0);
    byte[] zeroFromKind = withPending.clone();
    Arrays.fill(zeroFromKind, complete.length + 5, zeroFromKind.length, (byte) 0);
    byte[] zeroFromMidBody = withPending.clone();
    Arrays.fill(zeroFromMidBody, complete.length + 40, zeroFromMidBody.length, (byte) 0);
    for (byte[] crashed : new byte[][]{zeroAfterLength, zeroMac, zeroMacAndMore, halfZeroMac, zeroFromKind,
      zeroFromMidBody}) {
      Files.write(file(USER), crashed);

      AnchorState loaded = log.load(USER).orElseThrow();

      assertThat(loaded.discardedTail()).isTrue();
      assertThat(loaded.intents()).isEmpty();
      assertThat(loaded.items()).containsOnlyKeys(ITEM_1);
    }
  }

  @Test
  void zerosInsideAnEarlierFrameAreTampering() throws IOException {
    AnchorState state = withCommittedItem();
    byte[] complete = Files.readAllBytes(file(USER));
    log.append(state, List.of(new AnchorRecord.Pending(ITEM_2, item(1, 2))));
    byte[] withPending = Files.readAllBytes(file(USER));
    // The frame before the last one ends in zeros, but an authenticated record follows it: not a torn write.
    Arrays.fill(withPending, complete.length - AnchorKeys.MAC_LENGTH / 2, complete.length, (byte) 0);
    Files.write(file(USER), withPending);

    assertRefused(() -> log.load(USER), AnchorLogException.Reason.TAMPERED);
  }

  @Test
  void aChangedFinalRecordFollowedByZerosIsTampering() throws IOException {
    withCommittedItem();
    byte[] bytes = Files.readAllBytes(file(USER));
    bytes[bytes.length - AnchorKeys.MAC_LENGTH - 1] ^= 1;
    Files.write(file(USER), Arrays.copyOf(bytes, bytes.length + 64));

    assertRefused(() -> log.load(USER), AnchorLogException.Reason.TAMPERED);
  }

  @Test
  void onlyAFrameEndingInZerosWithNothingAfterItIsTorn() {
    // A commit frame: length 26, version 1, kind 4, then 24 body bytes and a 32-byte MAC, 62 bytes in all.
    byte[] frame = new byte[4 + 26 + AnchorKeys.MAC_LENGTH];
    ByteBuffer.wrap(frame).putInt(26).put((byte) 1).put((byte) 4);
    Arrays.fill(frame, 6, frame.length, (byte) 7);

    byte[] zeroMacEnd = frame.clone();
    Arrays.fill(zeroMacEnd, frame.length - 5, frame.length, (byte) 0);
    assertThat(AnchorLog.zeroFilledFrom(zeroMacEnd, 0)).isTrue();
    assertThat(AnchorLog.zeroFilledFrom(Arrays.copyOf(zeroMacEnd, frame.length + 10), 0)).isTrue();

    byte[] zeroFromKind = frame.clone();
    Arrays.fill(zeroFromKind, 5, frame.length, (byte) 0);
    assertThat(AnchorLog.zeroFilledFrom(zeroFromKind, 0)).isTrue();

    // A non-zero last byte after zeros, or a complete frame with zeros only after it, was changed.
    byte[] zerosThenByte = zeroMacEnd.clone();
    zerosThenByte[frame.length - 1] = 1;
    assertThat(AnchorLog.zeroFilledFrom(zerosThenByte, 0)).isFalse();
    assertThat(AnchorLog.zeroFilledFrom(Arrays.copyOf(frame, frame.length + 10), 0)).isFalse();

    // A claimed end past the file, or a length or kind no writer produces, was changed.
    byte[] longer = zeroMacEnd.clone();
    ByteBuffer.wrap(longer).putInt(98);
    assertThat(AnchorLog.zeroFilledFrom(longer, 0)).isFalse();
    byte[] snapshotKind = zeroMacEnd.clone();
    snapshotKind[5] = 1;
    ByteBuffer.wrap(snapshotKind).putInt(54);
    assertThat(AnchorLog.zeroFilledFrom(Arrays.copyOf(snapshotKind, 4 + 54 + AnchorKeys.MAC_LENGTH), 0)).isFalse();
  }

  @Test
  void aSnapshotAfterTheFirstRecordIsTampering() throws IOException {
    byte[] userKey = AnchorKeys.userKey(keys.bytes(KEY_A), USER);
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    out.writeBytes("KNANCHOR".getBytes(StandardCharsets.US_ASCII));
    out.write(1);
    byte[] mac = frame(out, userKey, new byte[32],
      AnchorRecordCodec.encode(0, new AnchorRecord.Snapshot(KEY_A, Map.of(), Map.of())));
    mac = frame(out, userKey, mac, AnchorRecordCodec.encode(1, new AnchorRecord.Snapshot(KEY_A, Map.of(), Map.of())));
    frame(out, userKey, mac, AnchorRecordCodec.encode(2, new AnchorRecord.Pending(ITEM_1, item(1, 1))));
    Path users = directory.subdirectory(directory.subdirectory("anchor"), "users");
    directory.writeAtomically(users.resolve(USER + ".log"), out.toByteArray());

    assertRefused(() -> log.load(USER), AnchorLogException.Reason.TAMPERED);
  }

  @Test
  void aRaisedLengthThatWouldHideLaterRecordsIsTampering() throws IOException {
    AnchorState state = withCommittedItem();
    long commitFrame = Files.size(file(USER)) - (4 + 26 + AnchorKeys.MAC_LENGTH);
    log.append(state, List.of(new AnchorRecord.Pending(ITEM_2, item(1, 2))));
    byte[] bytes = Files.readAllBytes(file(USER));
    ByteBuffer.wrap(bytes).putInt((int) commitFrame, 98);
    Files.write(file(USER), bytes);

    assertRefused(() -> log.load(USER), AnchorLogException.Reason.TAMPERED);
  }

  @Test
  void aCutOffTailReplaysToAnOlderAnchor() throws IOException {
    AnchorState state = log.create(USER);
    log.append(state, List.of(new AnchorRecord.Pending(ITEM_1, item(1, 1))));
    long beforeCommit = Files.size(file(USER));
    log.append(state, List.of(new AnchorRecord.Commit(ITEM_1)));
    byte[] bytes = Files.readAllBytes(file(USER));
    Files.write(file(USER), Arrays.copyOf(bytes, (int) beforeCommit));

    AnchorState loaded = log.load(USER).orElseThrow();

    assertThat(loaded.discardedTail()).as("a clean cut is not a torn record").isFalse();
    assertThat(loaded.items()).as("the row in the database is newer than this anchor").isEmpty();
  }

  @Test
  void aLogUnderAKeyTheKeyringLacksIsUnverifiable() {
    withCommittedItem();
    keys.remove(KEY_A);

    assertRefused(() -> log.load(USER), AnchorLogException.Reason.UNVERIFIABLE);
  }

  @Test
  void aWrongHeaderOrAnIncompleteFirstRecordIsMalformed() throws IOException {
    withCommittedItem();
    byte[] bytes = Files.readAllBytes(file(USER));
    byte[] header = bytes.clone();
    header[0] = 'X';
    Files.write(file(USER), header);
    assertRefused(() -> log.load(USER), AnchorLogException.Reason.MALFORMED);

    Files.write(file(USER), Arrays.copyOf(bytes, AnchorLog.HEADER_LENGTH + 10));
    assertRefused(() -> log.load(USER), AnchorLogException.Reason.MALFORMED);
  }

  @Test
  void validMacsDoNotExcuseBrokenRules() throws IOException {
    byte[] userKey = AnchorKeys.userKey(keys.bytes(KEY_A), USER);
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    out.writeBytes("KNANCHOR".getBytes(StandardCharsets.US_ASCII));
    out.write(1);
    byte[] mac = frame(out, userKey, new byte[32],
      AnchorRecordCodec.encode(0, new AnchorRecord.Snapshot(KEY_A, Map.of(), Map.of())));
    frame(out, userKey, mac, AnchorRecordCodec.encode(2, new AnchorRecord.Pending(ITEM_1, item(1, 1))));
    Path users = directory.subdirectory(directory.subdirectory("anchor"), "users");
    directory.writeAtomically(users.resolve(USER + ".log"), out.toByteArray());

    assertRefused(() -> log.load(USER), AnchorLogException.Reason.MALFORMED);
  }

  @Test
  void anAppendAfterAnUnexpectedChangeIsRefusedAndLeavesTheFileAlone() throws IOException {
    AnchorState state = withCommittedItem();
    Files.write(file(USER), new byte[]{1}, java.nio.file.StandardOpenOption.APPEND);
    byte[] changed = Files.readAllBytes(file(USER));

    assertRefused(() -> log.append(state, List.of(new AnchorRecord.Pending(ITEM_1, item(2, 2)))),
      AnchorLogException.Reason.UNWRITABLE);

    assertThat(Files.readAllBytes(file(USER))).isEqualTo(changed);
    assertThat(state.intents()).isEmpty();
    assertThat(state.broken()).isTrue();
    assertRefused(() -> log.append(state, List.of(new AnchorRecord.Pending(ITEM_1, item(2, 2)))),
      AnchorLogException.Reason.UNWRITABLE);
  }

  @Test
  void aStaleStateNeverRemovesRecordsAnotherWrote() {
    AnchorState stale = withCommittedItem();
    AnchorState current = log.load(USER).orElseThrow();
    log.append(current, List.of(new AnchorRecord.Pending(ITEM_2, item(1, 2)), new AnchorRecord.Commit(ITEM_2)));

    assertRefused(() -> log.append(stale, List.of(new AnchorRecord.Delete(ITEM_1))),
      AnchorLogException.Reason.UNWRITABLE);

    assertThat(log.load(USER).orElseThrow().items()).containsOnlyKeys(ITEM_1, ITEM_2);
  }

  @Test
  void userKeysMatchAnIndependentHkdf() {
    byte[] master = new byte[32];
    Arrays.fill(master, (byte) 1);

    assertThat(java.util.HexFormat.of().formatHex(AnchorKeys.userKey(master, USER)))
      .isEqualTo("a39bc33e29f4120ea5b1283482c656756ba6edda5624c676e8aad01b19309f66");
  }

  @Test
  void compactionKeepsTheAnchorAndItsIntentsAndContinuesTheSequence() {
    AnchorState state = withCommittedItem();
    log.append(state, List.of(new AnchorRecord.Pending(ITEM_2, item(1, 2))));

    AnchorState compacted = log.rewrite(state);

    assertThat(state.broken()).isTrue();
    assertRefused(() -> log.append(state, List.of(new AnchorRecord.Commit(ITEM_2))),
      AnchorLogException.Reason.UNWRITABLE);
    assertThat(compacted.recordsSinceSnapshot()).isZero();
    assertThat(compacted.lastSequence()).isEqualTo(state.lastSequence() + 1);
    AnchorState loaded = log.load(USER).orElseThrow();
    assertThat(loaded.items()).isEqualTo(Map.of(ITEM_1, item(1, 1)));
    assertThat(loaded.intents()).isEqualTo(Map.of(ITEM_2, AnchorChange.to(item(1, 2))));
    log.append(compacted, List.of(new AnchorRecord.Commit(ITEM_2)));
    assertThat(log.load(USER).orElseThrow().items()).containsOnlyKeys(ITEM_1, ITEM_2);
  }

  @Test
  void reSigningMovesEveryOtherLogToTheActiveKeyAndKeepsItsAnchor() throws IOException {
    AnchorState state = withCommittedItem();
    log.append(state, List.of(new AnchorRecord.Pending(ITEM_2, item(1, 2))));
    AnchorState other = log.create(OTHER_USER);
    log.append(other, List.of(new AnchorRecord.Pending(ITEM_2, item(3, 3))));
    long sequence = state.lastSequence();
    assertThat(log.namedKeys()).isEqualTo(Map.of(USER, KEY_A, OTHER_USER, KEY_A));

    // A rotation: KEY_B becomes active, KEY_A keeps its bytes while it retires.
    keys.put(KEY_B, 2);
    keys.active = KEY_B;
    byte[] tampered = Files.readAllBytes(file(OTHER_USER));
    tampered[tampered.length - 33] ^= 1;
    Files.write(file(OTHER_USER), tampered);

    assertThat(log.resignAll()).isEqualTo(new AnchorLog.Resigned(1, 1));

    AnchorState loaded = log.load(USER).orElseThrow();
    assertThat(loaded.masterKeyId()).isEqualTo(KEY_B);
    assertThat(loaded.items()).isEqualTo(Map.of(ITEM_1, item(1, 1)));
    assertThat(loaded.intents()).isEqualTo(Map.of(ITEM_2, AnchorChange.to(item(1, 2))));
    assertThat(loaded.lastSequence()).isEqualTo(sequence + 1);
    // The tampered log is left as it was, still naming the old key, which therefore stays in use.
    assertThat(Files.readAllBytes(file(OTHER_USER))).isEqualTo(tampered);
    assertThat(log.namedKeys()).isEqualTo(Map.of(USER, KEY_B, OTHER_USER, KEY_A));
    // Once the old key is gone, only the re-signed log still verifies.
    keys.remove(KEY_A);
    assertThat(log.load(USER).orElseThrow().masterKeyId()).isEqualTo(KEY_B);
    assertRefused(() -> log.load(OTHER_USER), AnchorLogException.Reason.UNVERIFIABLE);
    assertThat(log.resignAll()).isEqualTo(new AnchorLog.Resigned(0, 1));
    assertThat(log.activeKeyId()).isEqualTo(KEY_B);
  }

  @Test
  void namedKeysIgnoresOtherFilesAndRefusesALogWhoseFirstRecordCannotBeRead() throws IOException {
    log.create(USER);
    log.create(OTHER_USER);
    Files.writeString(file(USER).resolveSibling("notes.txt"), "not a log");
    assertThat(log.namedKeys()).isEqualTo(Map.of(USER, KEY_A, OTHER_USER, KEY_A));

    // Fails closed, as load does: an unreadable log might name any key, so none may lose its bytes.
    Files.write(file(OTHER_USER), "KNANCHOR".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
    assertRefused(log::namedKeys, AnchorLogException.Reason.MALFORMED);
    Files.write(file(OTHER_USER), new byte[]{1, 2, 3});
    assertRefused(log::namedKeys, AnchorLogException.Reason.MALFORMED);
  }

  @Test
  void compactionRecordsKnownCommitsAndRefusesOnesThatDoNotFit() {
    AnchorState state = withCommittedItem();
    log.append(state, List.of(new AnchorRecord.Pending(ITEM_2, item(1, 2)), new AnchorRecord.Delete(ITEM_1)));
    byte[] onFile = log.fileDigest(USER);

    // A known commit must be the change its pending record intends.
    assertRefused(() -> log.rewrite(state, Map.of(ITEM_2, AnchorChange.to(item(1, 3)))),
      AnchorLogException.Reason.MALFORMED);
    // One with no pending record left must already be anchored.
    assertRefused(() -> log.rewrite(state, Map.of(UUID.randomUUID(), AnchorChange.to(item(1, 3)))),
      AnchorLogException.Reason.MALFORMED);
    assertThat(state.broken()).as("a refusal writes nothing").isFalse();
    assertThat(log.fileDigest(USER)).isEqualTo(onFile);

    AnchorState compacted = log.rewrite(state,
      Map.of(ITEM_2, AnchorChange.to(item(1, 2)), ITEM_1, AnchorChange.removal()));

    AnchorState loaded = log.load(USER).orElseThrow();
    assertThat(loaded.items()).isEqualTo(Map.of(ITEM_2, item(1, 2)));
    assertThat(loaded.intents()).isEmpty();
    assertThat(compacted.items()).isEqualTo(loaded.items());
    assertThat(loaded.lastSequence()).isEqualTo(state.lastSequence() + 1);
    // A commit already on file is accepted when the anchor holds it.
    assertThat(log.rewrite(compacted, Map.of(ITEM_2, AnchorChange.to(item(1, 2)))).items())
      .isEqualTo(Map.of(ITEM_2, item(1, 2)));
  }

  @Test
  void rewritingAfterARotationMovesTheLogToTheNewKey() {
    AnchorState state = withCommittedItem();
    keys.put(KEY_B, 2);
    keys.active = KEY_B;

    AnchorState resigned = log.rewrite(state);
    keys.remove(KEY_A);

    assertThat(resigned.masterKeyId()).isEqualTo(KEY_B);
    AnchorState loaded = log.load(USER).orElseThrow();
    assertThat(loaded.masterKeyId()).isEqualTo(KEY_B);
    assertThat(loaded.items()).isEqualTo(Map.of(ITEM_1, item(1, 1)));
  }

  @Test
  void aReplacementStartsFromTheGivenItemsEvenForAnUnverifiableLog() {
    withCommittedItem();
    keys.put(KEY_B, 2);
    keys.active = KEY_B;
    keys.remove(KEY_A);

    log.replace(USER, 7, Map.of(ITEM_2, item(3, 3)));

    AnchorState loaded = log.load(USER).orElseThrow();
    assertThat(loaded.items()).isEqualTo(Map.of(ITEM_2, item(3, 3)));
    assertThat(loaded.lastSequence()).isEqualTo(7);
  }

  @Test
  void createRefusesAnExistingLog() {
    withCommittedItem();

    assertRefused(() -> log.create(USER), AnchorLogException.Reason.UNWRITABLE);
  }

  @Test
  void filesThatAreNotLogsAreNotUsers() throws IOException {
    withCommittedItem();
    Path users = file(USER).getParent();
    Files.createFile(users.resolve("notes.txt"));
    Files.createFile(users.resolve("0000000A-0000-4000-8000-00000000000B.log"));

    assertThat(log.users()).containsExactly(USER);
  }

  @Test
  void messagesCarryNoContent() {
    for (AnchorLogException.Reason reason : AnchorLogException.Reason.values())
      assertThat(new AnchorLogException(reason).getMessage()).startsWith("anchor log refused: ")
        .doesNotContain(USER.toString());
  }

  private AnchorState withCommittedItem() {
    AnchorState state = log.create(USER);
    log.append(state, List.of(new AnchorRecord.Pending(ITEM_1, item(1, 1))));
    log.append(state, List.of(new AnchorRecord.Commit(ITEM_1)));
    return state;
  }

  private Path file(UUID userId) {
    return directory.path().resolve("anchor").resolve("users").resolve(userId + ".log");
  }

  static AnchorItemState item(long generation, int seed) {
    byte[] envelope = new byte[32];
    byte[] details = new byte[32];
    Arrays.fill(envelope, (byte) seed);
    Arrays.fill(details, (byte) (seed + 100));
    return new AnchorItemState(generation, envelope, details);
  }

  private static byte[] frame(ByteArrayOutputStream out, byte[] key, byte[] previousMac, byte[] body) {
    byte[] length = ByteBuffer.allocate(4).putInt(body.length).array();
    byte[] mac = AnchorKeys.hmac(key, previousMac, length, body);
    out.writeBytes(length);
    out.writeBytes(body);
    out.writeBytes(mac);
    return mac;
  }

  private static void assertRefused(Runnable action, AnchorLogException.Reason reason) {
    assertThatThrownBy(action::run).isInstanceOfSatisfying(AnchorLogException.class,
      e -> assertThat(e.reason()).isEqualTo(reason));
  }

  private static final class TestKeys implements AnchorMasterKeys {
    private final Map<String, byte[]> keys = new HashMap<>();
    private String active;

    TestKeys(String active) {
      this.active = active;
    }

    void put(String id, int seed) {
      byte[] key = new byte[32];
      Arrays.fill(key, (byte) seed);
      keys.put(id, key);
    }

    void remove(String id) {
      keys.remove(id);
    }

    byte[] bytes(String id) {
      return keys.get(id).clone();
    }

    @Override
    public String activeKeyId() {
      return active;
    }

    @Override
    public Optional<byte[]> keyCopy(String masterKeyId) {
      return Optional.ofNullable(keys.get(masterKeyId)).map(byte[]::clone);
    }
  }
}
