package dev.keynest.manager.vault;

import dev.keynest.manager.anchor.AnchorItemState;
import dev.keynest.manager.anchor.AnchorLog;
import dev.keynest.manager.anchor.AnchorState;
import dev.keynest.manager.auth.UserAccount;
import dev.keynest.manager.auth.UserAccountRepository;
import dev.keynest.manager.keyring.KeyringRuntime;
import dev.keynest.manager.testing.TestAccounts;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR-0025 §2 with the anchor on: every write path records its pending and commit records, rollbacks record an abort,
 * failed appends refuse or report the write as uncertain, and the next write reconciles what a failure left behind.
 */
@SpringBootTest(properties = {"keynest.vault.anchor.enabled=true", "keynest.rate-limit.enabled=false"})
class VaultAnchorIntegrationTest {

  private static final String PASSWORD = "Vq7!mZ2#pL9$wX4&kR";

  @Autowired
  private VaultBatchDeleteService batchDelete;

  @Autowired
  VaultService vault;
  @Autowired
  VaultItemRepository items;
  @Autowired
  UserAccountRepository users;
  @Autowired
  VaultAnchor anchor;
  @Autowired
  KeyringRuntime keyring;
  @Autowired
  JdbcTemplate jdbc;
  @Autowired
  PlatformTransactionManager transactions;

  @AfterEach
  void clearFaultsAndCheckTheLockWasReleased() {
    anchor.faults(step -> {
    });
    anchor.lockWait(Duration.ofSeconds(30));
    // Every test writes on one thread and the lock is reentrant, so a lock a failure path left held would go unseen.
    assertThat(anchor.writerLock().isLocked()).isFalse();
  }

  @Test
  void aWriteThatCannotTakeTheWriterLockIsRefused() throws Exception {
    UserAccount owner = user();
    long before = items.count();
    CountDownLatch held = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    Thread holder = new Thread(() -> {
      anchor.writerLock().lock();
      try {
        held.countDown();
        release.await();
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
      } finally {
        anchor.writerLock().unlock();
      }
    });
    holder.start();
    try {
      assertThat(held.await(10, TimeUnit.SECONDS)).isTrue();
      anchor.lockWait(Duration.ofMillis(100));

      assertThatThrownBy(() -> create(owner, "Waiting")).isInstanceOf(VaultAnchorUnavailable.class);
      assertThat(items.count()).isEqualTo(before);
    } finally {
      release.countDown();
      holder.join(10_000);
    }
    anchor.lockWait(Duration.ofSeconds(30));
    create(owner, "After");
    assertThat(items.count()).isEqualTo(before + 1);
  }

  @Test
  void createUpdateAndDeleteAreRecordedAndMatchTheRows() {
    UserAccount owner = user();
    assertThat(anchor.enabled()).isTrue();
    assertThat(log().exists(owner.getId())).isFalse();

    UUID id = create(owner, "Mail").id();
    AnchorState created = anchored(owner);
    assertThat(created.intents()).isEmpty();
    assertThat(created.item(id)).contains(committedState(id));
    assertThat(created.item(id).orElseThrow().generation()).isEqualTo(1);

    vault.update(owner, id,
      new VaultService.UpdateVaultItemRequest("Mail, renamed", null, null, null, null, null, null));
    AnchorItemState renamed = anchored(owner).item(id).orElseThrow();
    // ADR-0035 §1: a rename is a new generation, with the same secret sealed again beside the new metadata.
    assertThat(renamed.generation()).isEqualTo(2);
    assertThat(renamed.sameEnvelope(created.item(id).orElseThrow())).isFalse();
    assertThat(renamed.sameDetails(created.item(id).orElseThrow())).isFalse();
    assertThat(renamed).isEqualTo(committedState(id));

    vault.update(owner, id,
      new VaultService.UpdateVaultItemRequest("Mail, renamed", null, null, PASSWORD, null, null, null));
    AnchorItemState rotated = anchored(owner).item(id).orElseThrow();
    assertThat(rotated.generation()).isEqualTo(3);
    assertThat(rotated.sameEnvelope(renamed)).isFalse();
    assertThat(rotated).isEqualTo(committedState(id));

    // ADR-0036 §5: moving to Recently deleted is recorded as a change of the details at the same generation.
    vault.delete(owner, id);
    AnchorItemState moved = anchored(owner).item(id).orElseThrow();
    assertThat(moved.generation()).isEqualTo(3);
    assertThat(moved.sameEnvelope(rotated)).isTrue();
    assertThat(moved.sameDetails(rotated)).isFalse();
    assertThat(moved).isEqualTo(committedState(id));

    batchDelete.deletePermanently(owner.getId(), java.util.List.of(id), () -> {
    });
    AnchorState deleted = anchored(owner);
    assertThat(deleted.item(id)).isEmpty();
    assertThat(deleted.intents()).isEmpty();
  }

  @Test
  void aWriteThatChangesNothingTheAnchorCoversAppendsNothing() {
    UserAccount owner = user();
    UUID id = create(owner, "Unchanged").id();
    long before = anchored(owner).lastSequence();

    transaction().executeWithoutResult(status -> {
      VaultItem item = items.findById(id).orElseThrow();
      item.setEnvelopeBytes(item.getEnvelopeBytes().clone());
    });

    assertThat(anchored(owner).lastSequence()).isEqualTo(before);
    assertThat(anchored(owner).item(id)).contains(committedState(id));
  }

  @Test
  void aRollbackAfterThePendingRecordAppendsAnAbort() {
    UserAccount owner = user();
    UUID kept = create(owner, "Kept").id();
    UUID id = UUID.randomUUID();

    assertThatThrownBy(() -> transaction().executeWithoutResult(status -> {
      items.save(item(id, owner, "Rolled back"));
      TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
        @Override
        public void beforeCommit(boolean readOnly) {
          throw new IllegalStateException("refused after step 1");
        }
      });
    })).hasMessage("refused after step 1");

    AnchorState state = anchored(owner);
    assertThat(items.findById(id)).isEmpty();
    assertThat(state.item(id)).isEmpty();
    assertThat(state.intents()).isEmpty();
    assertThat(state.item(kept)).contains(committedState(kept));
  }

  @Test
  void aFailedPendingAppendRefusesTheWrite() {
    UserAccount owner = user();
    create(owner, "First");
    anchor.faults(step -> {
      if (step == VaultAnchor.Step.PENDING)
        throw new IllegalStateException("disk full");
    });

    assertThatThrownBy(() -> create(owner, "Second")).isInstanceOf(VaultAnchorUnavailable.class)
      .hasMessage(VaultAnchorUnavailable.MESSAGE);

    assertThat(items.findByUserIdOrderByUpdatedAtDesc(owner.getId())).extracting(VaultItem::getLabel)
      .containsExactly("First");
    assertThat(anchored(owner).items()).hasSize(1);
  }

  @Test
  void aFailedCommitAppendReportsTheWriteAsUncertainAndTheNextWriteRecordsIt() {
    UserAccount owner = user();
    UUID first = create(owner, "First").id();
    anchor.faults(step -> {
      if (step == VaultAnchor.Step.COMMIT)
        throw new IllegalStateException("disk full");
    });

    assertThatThrownBy(() -> vault.update(owner, first,
      new VaultService.UpdateVaultItemRequest("First, renamed", null, null, null, null, null, null)))
      .isInstanceOf(VaultWriteUncertain.class).hasMessage(VaultWriteUncertain.MESSAGE);
    // The commit happened; the log still holds its pending record.
    assertThat(items.findById(first).orElseThrow().getLabel()).isEqualTo("First, renamed");
    assertThat(anchored(owner).intent(first)).isPresent();

    anchor.faults(step -> {
    });
    UUID second = create(owner, "Second").id();

    AnchorState state = anchored(owner);
    assertThat(state.intents()).isEmpty();
    assertThat(state.item(first)).contains(committedState(first));
    assertThat(state.item(second)).contains(committedState(second));
  }

  @Test
  void aKnownCommitAcceptsOnlyItsNewState() {
    UserAccount owner = user();
    UUID first = create(owner, "First").id();
    anchor.faults(step -> {
      if (step == VaultAnchor.Step.COMMIT)
        throw new IllegalStateException("disk full");
    });
    assertThatThrownBy(() -> vault.update(owner, first,
      new VaultService.UpdateVaultItemRequest("First, renamed", null, null, null, null, null, null)))
      .isInstanceOf(VaultWriteUncertain.class);
    anchor.faults(step -> {
    });
    // The committed row is put back to its old details behind the API's back, as a database rollback would.
    jdbc.update("UPDATE vault_items SET label = ? WHERE id = ?", "First", first);

    assertThatThrownBy(() -> create(owner, "Second")).isInstanceOf(VaultAnchorUnavailable.class);

    assertThat(anchored(owner).intent(first)).isPresent();
    // The rolled-back row is refused at read too: it is neither the anchored state nor the known commit.
    assertThatThrownBy(() -> vault.get(owner, first)).isInstanceOf(VaultItemUnavailable.class);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM vault_items WHERE user_id = ?", Long.class, owner.getId()))
      .isEqualTo(1L);
  }

  @Test
  void aFailedAbortAppendLeavesThePendingRecordForTheNextWriteToResolve() {
    UserAccount owner = user();
    create(owner, "Kept");
    UUID id = UUID.randomUUID();
    anchor.faults(step -> {
      if (step == VaultAnchor.Step.ABORT)
        throw new IllegalStateException("disk full");
    });
    assertThatThrownBy(() -> transaction().executeWithoutResult(status -> {
      items.save(item(id, owner, "Rolled back"));
      TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
        @Override
        public void beforeCommit(boolean readOnly) {
          throw new IllegalStateException("refused after step 1");
        }
      });
    })).hasMessage("refused after step 1");
    assertThat(anchored(owner).intent(id)).isPresent();
    anchor.faults(step -> {
    });

    UUID next = create(owner, "Next").id();

    AnchorState state = anchored(owner);
    assertThat(state.intents()).isEmpty();
    assertThat(state.item(id)).isEmpty();
    assertThat(state.item(next)).contains(committedState(next));
  }

  @Test
  void aRowThatMatchesNeitherStateOfItsPendingRecordRefusesTheUsersWrites() {
    UserAccount owner = user();
    UUID first = create(owner, "First").id();
    anchor.faults(step -> {
      if (step == VaultAnchor.Step.ABORT)
        throw new IllegalStateException("disk full");
    });
    assertThatThrownBy(() -> transaction().executeWithoutResult(status -> {
      // A plain column: a sealed detail would wait in memory for the seal and write nothing (ADR-0035 §1).
      items.findById(first).orElseThrow().setNotifyBeforeDays(99);
      TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
        @Override
        public void beforeCommit(boolean readOnly) {
          throw new IllegalStateException("refused after step 1");
        }
      });
    })).hasMessage("refused after step 1");
    anchor.faults(step -> {
    });
    jdbc.update("UPDATE vault_items SET label = ? WHERE id = ?", "Changed elsewhere", first);

    assertThatThrownBy(() -> create(owner, "Second")).isInstanceOf(VaultAnchorUnavailable.class);
    // Another user's writes are not affected.
    UserAccount other = user();
    UUID theirs = create(other, "Theirs").id();
    assertThat(anchored(other).item(theirs)).contains(committedState(theirs));
  }

  @Test
  void oneTransactionRecordsEveryUserItChanges() {
    UserAccount one = user();
    UserAccount two = user();
    UUID a = UUID.randomUUID();
    UUID b = UUID.randomUUID();
    UUID c = UUID.randomUUID();

    transaction().executeWithoutResult(status -> {
      items.save(item(a, one, "A"));
      items.save(item(b, one, "B"));
      items.save(item(c, two, "C"));
    });

    assertThat(anchored(one).items()).containsOnlyKeys(a, b);
    assertThat(anchored(two).items()).containsOnlyKeys(c);
    assertThat(anchored(one).item(b)).contains(committedState(b));
  }

  @Test
  void anItemCreatedAndDeletedInOneTransactionIsNeverAnchored() {
    UserAccount owner = user();
    create(owner, "Kept");
    long before = anchored(owner).lastSequence();
    UUID id = UUID.randomUUID();

    transaction().executeWithoutResult(status -> {
      items.saveAndFlush(item(id, owner, "Brief"));
      items.deleteById(id);
    });

    assertThat(anchored(owner).lastSequence()).isEqualTo(before);
    assertThat(anchored(owner).item(id)).isEmpty();
  }

  @Test
  void theRowAsWrittenAndAsReadBackGiveTheSameState() {
    UserAccount owner = user();
    UUID id = UUID.randomUUID();
    VaultItem written = items.save(new VaultItem(id, owner.getId(), "Präzise ✓", null, null, new byte[]{9, 8, 7},
      "keynest.default.v1", null, Instant.parse("2026-12-31T23:59:59.123456789Z"), null, null,
      Instant.parse("2026-12-01T00:00:00.000000999Z"), Instant.parse("2026-12-01T00:00:00.000001Z")));

    assertThat(VaultAnchorRow.of(written).state()).isEqualTo(committedState(id));
    assertThat(anchored(owner).item(id)).contains(committedState(id));
  }

  private VaultService.VaultItemView create(UserAccount owner, String label) {
    return vault.create(owner, new VaultService.CreateVaultItemRequest(label, "https://example.test/" + label.length(),
      "someone@example.test", null, true, null, null, null));
  }

  private UserAccount user() {
    return users.save(
      TestAccounts.account(UUID.randomUUID(), UUID.randomUUID() + "@example.test", "fixture-hash", Instant.now()));
  }

  private static VaultItem item(UUID id, UserAccount owner, String label) {
    Instant now = Instant.now();
    return new VaultItem(id, owner.getId(), label, "https://example.test", "someone@example.test", new byte[]{1, 2, 3},
      "keynest.default.v1", 1, null, now, 14, now, now);
  }

  private TransactionTemplate transaction() {
    return new TransactionTemplate(transactions);
  }

  private AnchorLog log() {
    return keyring.anchorLog().orElseThrow();
  }

  private AnchorState anchored(UserAccount owner) {
    return log().load(owner.getId()).orElseThrow();
  }

  private AnchorItemState committedState(UUID id) {
    List<Map<String, Object>> found = jdbc.queryForList("SELECT id FROM vault_items WHERE id = ?", id);
    assertThat(found).hasSize(1);
    return jdbc.query("SELECT " + VaultAnchorRow.COLUMNS + " FROM vault_items WHERE id = ?",
      (row, number) -> VaultAnchorRow.read(row).state(), id).getFirst();
  }
}
