package dev.keynest.manager.keyring;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static dev.keynest.manager.keyring.SweepFixture.NOW;
import static org.assertj.core.api.Assertions.assertThat;

class MasterKeySweepTest {

  private final SweepFixture db = new SweepFixture();

  @Test
  void dataKeysUnderOlderKeysAreRewrappedInBatchesWithoutChangingThem() {
    MasterKey retiring = SweepFixture.master(MasterKeyState.RETIRING, NOW);
    KeyringFile keyring = SweepFixture.keyring(1, null, retiring);
    MasterKey active = keyring.active();
    for (int i = 0; i < 5; i++)
      db.store(retiring);
    String alreadyMoved = db.store(active);
    byte[] untouched = db.wrapped(alreadyMoved);

    MasterKeySweep.Result result = db.sweep(2).run(keyring, NOW);

    assertThat(result.rewrapped()).isEqualTo(5);
    assertThat(result.failed()).isZero();
    assertThat(result.verified()).isTrue();
    assertThat(result.unreadable()).isZero();
    assertThat(result.referencedKeyIds()).containsExactly(active.id());
    assertThat(db.ids()).hasSize(6).allSatisfy(id -> {
      assertThat(db.wrappingKeyId(id)).isEqualTo(active.id());
      assertThat(db.column(id)).isEqualTo(active.id());
      assertThat(db.unwrapWith(id, active)).isEqualTo(SweepFixture.dataKey(id));
    });
    assertThat(db.wrapped(alreadyMoved)).isEqualTo(untouched);
    assertThat(db.sweep(2).run(keyring, NOW).rewrapped()).as("a second run has nothing left").isZero();
  }

  @Test
  void anEditedBookkeepingColumnDoesNotMakeARowLookFinished() {
    MasterKey retiring = SweepFixture.master(MasterKeyState.RETIRING, NOW);
    KeyringFile keyring = SweepFixture.keyring(1, null, retiring);
    String id = db.store(retiring);
    db.jdbc.update("UPDATE user_data_keys SET master_key_id = ?", keyring.active().id());

    MasterKeySweep.Result result = db.sweep(MasterKeySweep.BATCH_SIZE).run(keyring, NOW);

    assertThat(result.rewrapped()).isEqualTo(1);
    assertThat(db.wrappingKeyId(id)).isEqualTo(keyring.active().id());
    assertThat(result.verified()).isTrue();
  }

  @Test
  void anInterruptedSweepResumesWithTheRowsThatAreLeft() {
    MasterKey retiring = SweepFixture.master(MasterKeyState.RETIRING, NOW);
    KeyringFile keyring = SweepFixture.keyring(1, null, retiring);
    for (int i = 0; i < 4; i++)
      db.store(retiring);
    List<String> ids = db.ids();
    // As if a first run moved the first two rows, then stopped.
    for (String id : ids.subList(0, 2)) {
      byte[] key = keyring.active().keyCopy();
      db.jdbc.update("UPDATE user_data_keys SET wrapped_key = ? WHERE data_key_id = ?",
        db.wrapping.wrap(keyring.active().id(), key, db.user(id), id, SweepFixture.dataKey(id)), id);
    }

    MasterKeySweep.Result result = db.sweep(3).run(keyring, NOW);

    assertThat(result.rewrapped()).isEqualTo(2);
    assertThat(result.verified()).isTrue();
  }

  @Test
  void aRowChangedAfterItWasReadIsNotOverwritten() {
    MasterKey retiring = SweepFixture.master(MasterKeyState.RETIRING, NOW);
    KeyringFile keyring = SweepFixture.keyring(1, null, retiring);
    String id = db.store(retiring);
    byte[] concurrent = new byte[]{2, 1, 2, 3};
    var racing = new org.springframework.transaction.support.TransactionTemplate(
      db.transactions.getTransactionManager()) {
      @Override
      public <T> T execute(org.springframework.transaction.support.TransactionCallback<T> action) {
        db.jdbc.update("UPDATE user_data_keys SET wrapped_key = ? WHERE data_key_id = ?", concurrent, id);
        return super.execute(action);
      }
    };

    MasterKeySweep.Result result = new MasterKeySweep(db.jdbc, racing, db.wrapping, 10).run(keyring, NOW);

    assertThat(result.rewrapped()).isZero();
    assertThat(db.wrapped(id)).isEqualTo(concurrent);
    assertThat(result.verified()).isFalse();
  }

  @Test
  void aRowThatDoesNotAuthenticateIsCountedAndBlocksRetirementWhileTheOthersMove() {
    MasterKey retiring = SweepFixture.master(MasterKeyState.RETIRING, NOW);
    KeyringFile keyring = SweepFixture.keyring(1, null, retiring);
    String moved = db.store(retiring);
    String moved2 = db.store(retiring);
    String bad = db.store(retiring);
    // A row moved to another user no longer authenticates (the AAD binds the user).
    db.jdbc.update("UPDATE user_data_keys SET user_id = ? WHERE data_key_id = ?", UUID.randomUUID(), bad);
    String garbage = db.store(retiring);
    db.jdbc.update("UPDATE user_data_keys SET wrapped_key = ? WHERE data_key_id = ?", new byte[]{2, 0}, garbage);

    MasterKeySweep.Result result = db.sweep(1).run(keyring, NOW);

    assertThat(result.rewrapped()).isEqualTo(2);
    assertThat(result.failed()).isEqualTo(2);
    assertThat(result.verified()).isFalse();
    assertThat(result.referencedKeyIds()).containsExactlyInAnyOrder(keyring.active().id(), retiring.id(),
      VaultEnvelopeInventory.UNREADABLE);
    assertThat(db.wrappingKeyId(moved)).isEqualTo(keyring.active().id());
    assertThat(db.wrappingKeyId(moved2)).isEqualTo(keyring.active().id());
    assertThat(db.wrappingKeyId(bad)).isEqualTo(retiring.id());
  }

  @Test
  void theCheckBeforeRetirementUnwrapsUnderTheActiveKeyItself() {
    KeyringFile keyring = SweepFixture.keyring(1, null);
    String id = db.store(keyring.active());
    db.jdbc.update("UPDATE user_data_keys SET user_id = ? WHERE data_key_id = ?", UUID.randomUUID(), id);

    MasterKeySweep.Result result = db.sweep(10).run(keyring, NOW);

    assertThat(result.rewrapped()).isZero();
    assertThat(result.failed()).isZero();
    assertThat(result.verified()).as("a row naming the active key that does not unwrap fails the check").isFalse();
    assertThat(result.unreadable()).isEqualTo(1);
  }

  @Test
  void aRowNamingAKeyTheKeyringLacksIsLeftAndReported() {
    KeyringFile keyring = SweepFixture.keyring(1, null);
    MasterKey stranger = SweepFixture.master(MasterKeyState.ACTIVE, Instant.EPOCH);
    String id = db.store(stranger);

    MasterKeySweep.Result result = db.sweep(10).run(keyring, NOW);

    assertThat(result.failed()).isEqualTo(1);
    assertThat(result.verified()).isFalse();
    assertThat(result.referencedKeyIds()).containsExactly(stranger.id());
    assertThat(db.wrappingKeyId(id)).isEqualTo(stranger.id());
  }

  @Test
  void anEmptyTablePassesTheCheck() {
    MasterKeySweep.Result result = db.sweep(10).run(SweepFixture.keyring(0, null), NOW);

    assertThat(result.verified()).isTrue();
    assertThat(result.referencedKeyIds()).isEmpty();
  }
}
