package dev.keynest.manager.keyring;

import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static dev.keynest.manager.keyring.SweepFixture.NOW;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The restore merge rules (ADR-0026 §5). */
class KeyringMergeTest {

  private static final Instant LATER = NOW.plusSeconds(86_400);
  private final SecureRandom random = new SecureRandom();

  @Test
  void withTheKeyringLostTheBackupsKeysAreTakenWithANewEpochAndTheNextCounter() {
    KeyringFile backup = SweepFixture.keyring(4, NOW, SweepFixture.master(MasterKeyState.RETIRED, NOW));
    KeyringMerge.Result merge = KeyringMerge.merge(null, backup, Set.of(backup.active().id()), random, LATER);

    KeyringFile merged = merge.keyring();
    assertThat(merged.encode()).isNotEqualTo(backup.encode());
    assertThat(merged.keys()).extracting(MasterKey::id).containsExactlyElementsOf(ids(backup));
    assertThat(merged.active().id()).isEqualTo(backup.active().id());
    assertThat(merged.pending().id()).isEqualTo(backup.pending().id());
    assertThat(merged.counter()).isEqualTo(5);
    assertThat(merged.epoch()).isNotEqualTo(backup.epoch());
    assertThat(merged.lastBackup()).contains(NOW);
    assertThat(merge.added()).isEqualTo(3);
    assertThat(merge.present()).isZero();
    assertThat(merge.completesRotation()).isFalse();
  }

  @Test
  void withTheKeyringLostAndDataKeysUnderTheBackupsPendingKeyTheRotationIsCompleted() {
    KeyringFile backup = SweepFixture.keyring(2, NOW);
    String oldActive = backup.active().id();
    String pending = backup.pending().id();
    KeyringMerge.Result merge = KeyringMerge.merge(null, backup, Set.of(pending, oldActive), random, LATER);

    KeyringFile merged = merge.keyring();
    assertThat(merge.completesRotation()).isTrue();
    assertThat(merged.active().id()).isEqualTo(pending);
    assertThat(key(merged, oldActive).state()).isEqualTo(MasterKeyState.RETIRING);
    assertThat(merged.pending().id()).isNotIn(oldActive, pending);
    assertThat(merged.keys()).hasSize(3);
    // The new pending key is in no backup: the confirmation is cleared.
    assertThat(merged.lastBackup()).isEmpty();
    assertThat(merged.counter()).isEqualTo(3);
    assertThat(VaultKeys.canUnwrapWith(merged, pending)).isTrue();
    assertThat(VaultKeys.canUnwrapWith(merged, oldActive)).isTrue();
  }

  @Test
  void withACurrentKeyringItsActiveAndPendingKeysStayAndBackupOnlyKeysJoinAsRetired() {
    MasterKey retiredLongAgo = SweepFixture.master(MasterKeyState.RETIRED, NOW.minusSeconds(999));
    KeyringFile backup = SweepFixture.keyring(9, NOW.minusSeconds(10), retiredLongAgo);
    KeyringFile current = SweepFixture.keyring(3, NOW);

    KeyringMerge.Result merge = KeyringMerge.merge(current, backup, Set.of(), random, LATER);
    KeyringFile merged = merge.keyring();

    assertThat(merged.active().id()).isEqualTo(current.active().id());
    assertThat(merged.pending().id()).isEqualTo(current.pending().id());
    assertThat(key(merged, backup.active().id()).state()).isEqualTo(MasterKeyState.RETIRED);
    assertThat(key(merged, backup.active().id()).since()).isEqualTo(LATER);
    assertThat(key(merged, backup.pending().id()).state()).isEqualTo(MasterKeyState.RETIRED);
    // A key already retired keeps its retirement date, from which retention counts.
    assertThat(key(merged, retiredLongAgo.id()).since()).isEqualTo(retiredLongAgo.since());
    assertThat(merge.added()).isEqualTo(3);
    assertThat(merge.present()).isZero();
    assertThat(merged.counter()).isEqualTo(10);
    assertThat(merged.epoch()).isNotEqualTo(current.epoch()).isNotEqualTo(backup.epoch());
    assertThat(merged.lastBackup()).contains(NOW);
    assertThat(merge.completesRotation()).isFalse();
  }

  @Test
  void removedKeyBytesComeBackFromTheBackupInTheKeysCurrentStateAndDate() {
    MasterKey retired = SweepFixture.master(MasterKeyState.RETIRED, NOW.minusSeconds(500));
    KeyringFile backup = keyringWith(retired);
    KeyringFile current = keyringWith(retired.withoutKeyBytes(), backup.active(), backup.pending());

    KeyringMerge.Result merge = KeyringMerge.merge(current, backup, Set.of(), random, LATER);
    MasterKey restored = key(merge.keyring(), retired.id());

    assertThat(restored.hasKeyBytes()).isTrue();
    assertThat(restored.state()).isEqualTo(MasterKeyState.RETIRED);
    assertThat(restored.since()).isEqualTo(retired.since());
    assertThat(restored.keyEquals(retired.keyCopy())).isTrue();
    assertThat(merge.bytesRestored()).isEqualTo(1);
    assertThat(merge.present()).isEqualTo(3);
    assertThat(merge.added()).isZero();
  }

  @Test
  void oneKeyIdWithDifferentBytesOrDemoMarksRefusesTheRestore() {
    KeyringFile current = SweepFixture.keyring(0, null);
    MasterKey active = current.active();
    MasterKey impostor = new MasterKey(active.id(), MasterKeyState.RETIRED, false, active.createdAt(), active.since(),
      new byte[32]);
    KeyringFile backup = keyringWith(impostor);
    assertThatThrownBy(() -> KeyringMerge.merge(current, backup, Set.of(), random, LATER))
      .hasMessageStartingWith("keynest.keyring.restore refused: a key ID appears in both");

    MasterKey legacy = legacy("vault-legacy", false);
    KeyringFile currentWithLegacy = keyringWith(legacy);
    KeyringFile backupWithDemo = keyringWith(legacy("vault-legacy", true));
    assertThatThrownBy(() -> KeyringMerge.merge(currentWithLegacy, backupWithDemo, Set.of(), random, LATER))
      .hasMessageStartingWith("keynest.keyring.restore refused: a key ID appears in both");
  }

  @Test
  void twoDifferentLegacyKeysRefuseAndABackupLegacyKeyJoinsAKeyringWithout() {
    KeyringFile current = keyringWith(legacy("vault-a", false));
    KeyringFile backup = keyringWith(legacy("vault-b", false));
    assertThatThrownBy(() -> KeyringMerge.merge(current, backup, Set.of(), random, LATER))
      .hasMessage("keynest.keyring.restore refused: the backup and the current keyring hold different legacy keys");

    KeyringMerge.Result merge = KeyringMerge.merge(SweepFixture.keyring(0, null), backup, Set.of(), random, LATER);
    assertThat(merge.keyring().legacy()).map(MasterKey::id).contains("vault-b");
  }

  @Test
  void aMergeBeyondTheKeyLimitIsRefused() {
    MasterKey[] retired = new MasterKey[40];
    for (int i = 0; i < retired.length; i++)
      retired[i] = SweepFixture.master(MasterKeyState.RETIRED, NOW);
    KeyringFile current = SweepFixture.keyring(0, null, retired);
    MasterKey[] more = new MasterKey[30];
    for (int i = 0; i < more.length; i++)
      more[i] = SweepFixture.master(MasterKeyState.RETIRED, NOW);
    KeyringFile backup = SweepFixture.keyring(0, null, more);
    assertThatThrownBy(() -> KeyringMerge.merge(current, backup, Set.of(), random, LATER))
      .hasMessageStartingWith("keynest.keyring.restore refused: the merged keyring would hold 74 master keys");

    MasterKey[] sixtyTwo = new MasterKey[62];
    for (int i = 0; i < sixtyTwo.length; i++)
      sixtyTwo[i] = SweepFixture.master(MasterKeyState.RETIRED, NOW);
    KeyringFile backupFull = SweepFixture.keyring(0, null, sixtyTwo);
    assertThatThrownBy(() -> KeyringMerge.merge(null, backupFull, Set.of(backupFull.pending().id()), random, LATER))
      .hasMessageStartingWith("keynest.keyring.restore refused: the merged keyring would hold 65 master keys");
  }

  @Test
  void theInputsAreLeftAsTheyWere() {
    KeyringFile backup = SweepFixture.keyring(1, NOW);
    KeyringFile current = SweepFixture.keyring(2, NOW);
    byte[] backupBefore = backup.encode();
    byte[] currentBefore = current.encode();
    KeyringMerge.Result merge = KeyringMerge.merge(current, backup, Set.of(), random, LATER);
    merge.keyring().destroy();
    assertThat(backup.encode()).isEqualTo(backupBefore);
    assertThat(current.encode()).isEqualTo(currentBefore);
  }

  @Test
  void aCompromiseMarkInTheCurrentKeyringStaysWhenAnOlderBackupIsRestored() {
    KeyringFile before = SweepFixture.keyring(3, NOW);
    KeyringFile current = before.afterCompromise(random, NOW.plusSeconds(30));

    KeyringFile merged = KeyringMerge.merge(current, before, Set.of(), random, LATER).keyring();

    assertThat(key(merged, before.active().id())).satisfies(key -> {
      assertThat(key.state()).isEqualTo(MasterKeyState.RETIRING);
      assertThat(key.compromised()).isTrue();
    });
    assertThat(key(merged, before.pending().id()).compromised()).isTrue();
    assertThat(merged.active().id()).isEqualTo(current.active().id());
  }

  @Test
  void aMarkedKeyOnlyTheBackupHoldsJoinsAsRetiredWithoutTheMark() {
    KeyringFile marked = SweepFixture.keyring(3, NOW).afterCompromise(random, NOW.plusSeconds(30));
    String compromised = marked.keys().stream().filter(MasterKey::compromised).findFirst().orElseThrow().id();
    KeyringFile current = SweepFixture.keyring(5, NOW.plusSeconds(60));

    KeyringFile merged = KeyringMerge.merge(current, marked, Set.of(), random, LATER).keyring();

    assertThat(key(merged, compromised)).satisfies(key -> {
      assertThat(key.state()).isEqualTo(MasterKeyState.RETIRED);
      assertThat(key.compromised()).isFalse();
      assertThat(key.hasKeyBytes()).isTrue();
    });
  }

  @Test
  void withTheKeyringLostTheBackupsCompromiseMarksAreTakenAsTheyAre() {
    KeyringFile marked = SweepFixture.keyring(3, NOW).afterCompromise(random, NOW.plusSeconds(30));

    KeyringFile merged = KeyringMerge.merge(null, marked, Set.of(marked.active().id()), random, LATER).keyring();

    assertThat(merged.keys()).filteredOn(MasterKey::compromised).extracting(MasterKey::id)
      .containsExactlyInAnyOrderElementsOf(
        marked.keys().stream().filter(MasterKey::compromised).map(MasterKey::id).toList());
  }

  @Test
  void aBackupFromBeforeTheCompromiseProcedureBringsTheRemovedKeyBytesBackAsRetiredKeys() {
    // The documented limit: after such a restore, a start with retired-retention=0s removes the bytes again.
    KeyringFile before = SweepFixture.keyring(3, NOW);
    KeyringFile replaced = before.afterCompromise(random, NOW.plusSeconds(30));
    List<MasterKey> done = replaced.keys().stream()
      .map(key -> key.compromised()
        ? key.inState(MasterKeyState.RETIRED, NOW.plusSeconds(40)).withoutKeyBytes()
        : key.inState(key.state(), key.since()))
      .toList();
    KeyringFile current = replaced.withKeys(new ArrayList<>(done));

    KeyringFile merged = KeyringMerge.merge(current, before, Set.of(), random, LATER).keyring();

    assertThat(key(merged, before.active().id())).satisfies(key -> {
      assertThat(key.state()).isEqualTo(MasterKeyState.RETIRED);
      assertThat(key.since()).isEqualTo(NOW.plusSeconds(40));
      assertThat(key.hasKeyBytes()).isTrue();
      assertThat(key.compromised()).isFalse();
    });
  }

  private static KeyringFile keyringWith(MasterKey... keys) {
    List<MasterKey> all = new ArrayList<>(List.of(keys));
    if (all.stream().noneMatch(key -> key.state() == MasterKeyState.ACTIVE))
      all.add(SweepFixture.master(MasterKeyState.ACTIVE, NOW));
    if (all.stream().noneMatch(key -> key.state() == MasterKeyState.PENDING))
      all.add(SweepFixture.master(MasterKeyState.PENDING, NOW));
    return new KeyringFile(new byte[16], 0, null, all);
  }

  private static MasterKey legacy(String id, boolean demo) {
    byte[] key = new byte[32];
    key[0] = 7;
    return new MasterKey(id, MasterKeyState.LEGACY, demo, NOW, key);
  }

  private static MasterKey key(KeyringFile keyring, String id) {
    return keyring.keys().stream().filter(key -> key.id().equals(id)).findFirst().orElseThrow();
  }

  private static List<String> ids(KeyringFile keyring) {
    return keyring.keys().stream().map(MasterKey::id).toList();
  }
}
