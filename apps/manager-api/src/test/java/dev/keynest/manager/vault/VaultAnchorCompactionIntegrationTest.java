package dev.keynest.manager.vault;

import dev.keynest.manager.anchor.AnchorItemState;
import dev.keynest.manager.anchor.AnchorLog;
import dev.keynest.manager.anchor.AnchorState;
import dev.keynest.manager.auth.UserAccount;
import dev.keynest.manager.auth.UserAccountRepository;
import dev.keynest.manager.keyring.KeyringJobLock;
import dev.keynest.manager.keyring.KeyringRuntime;
import dev.keynest.manager.testing.TestAccounts;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Lock;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR-0025 §2, compaction: a log past the threshold becomes one snapshot of the anchor the process holds, with known
 * commits recorded and pending records kept; logs below it, users whose writer lock stays taken and runs that meet a
 * keyring job are left alone.
 */
@SpringBootTest(properties = {"keynest.vault.anchor.enabled=true", "keynest.rate-limit.enabled=false",
  "keynest.vault.anchor.compaction.cron=-", "keynest.vault.anchor.compaction.min-records=5"})
class VaultAnchorCompactionIntegrationTest {

  @Autowired
  VaultService vault;
  @Autowired
  VaultItemRepository items;
  @Autowired
  UserAccountRepository users;
  @Autowired
  VaultAnchor anchor;
  @Autowired
  VaultAnchorCompaction compaction;
  @Autowired
  KeyringJobLock jobs;
  @Autowired
  KeyringRuntime keyring;
  @Autowired
  JdbcTemplate jdbc;
  @Autowired
  PlatformTransactionManager transactions;

  @AfterEach
  void reset() {
    anchor.faults(step -> {
    });
    anchor.lockWait(Duration.ofSeconds(30));
    compaction.jobWait(VaultAnchorCompaction.JOB_WAIT);
    assertThat(anchor.writerLock().isLocked()).isFalse();
  }

  @Test
  void aLogPastTheThresholdBecomesOneSnapshotOfTheSameAnchor() {
    UserAccount owner = user();
    UUID first = create(owner, "First").id();
    UUID second = create(owner, "Second").id();
    UUID third = create(owner, "Third").id();
    AnchorState before = anchored(owner);
    assertThat(before.recordsSinceSnapshot()).isEqualTo(6);

    VaultAnchor.Compaction result = compaction.run().orElseThrow();

    assertThat(result.compacted()).isPositive();
    AnchorState after = anchored(owner);
    assertThat(after.recordsSinceSnapshot()).isZero();
    assertThat(after.lastSequence()).isEqualTo(before.lastSequence() + 1);
    assertThat(after.items()).isEqualTo(before.items()).containsOnlyKeys(first, second, third);
    assertThat(after.intents()).isEmpty();

    // Reads and writes go on against the compacted log.
    assertThat(vault.get(owner, first).label()).isEqualTo("First");
    vault.update(owner, second,
      new VaultService.UpdateVaultItemRequest("Second, renamed", null, null, null, null, null, null));
    assertThat(anchored(owner).item(second)).contains(committedState(second));
    assertThat(anchored(owner).recordsSinceSnapshot()).isEqualTo(2);
  }

  @Test
  void theRunFollowsTheCronSettingWithNightlyAt0330AsTheDefault() throws NoSuchMethodException {
    Scheduled scheduled = VaultAnchorCompaction.class.getDeclaredMethod("tick").getAnnotation(Scheduled.class);
    assertThat(scheduled.cron()).isEqualTo("${keynest.vault.anchor.compaction.cron:0 30 3 * * *}");
    assertThat(CronExpression.parse("0 30 3 * * *").next(LocalDateTime.of(2026, 12, 13, 12, 0)))
      .isEqualTo(LocalDateTime.of(2026, 12, 14, 3, 30));
  }

  @Test
  void aLogBelowTheThresholdIsLeftAlone() {
    UserAccount owner = user();
    create(owner, "Only");
    byte[] before = log().fileDigest(owner.getId());

    VaultAnchor.Compaction result = compaction.run().orElseThrow();

    assertThat(result.belowThreshold()).isPositive();
    assertThat(log().fileDigest(owner.getId())).isEqualTo(before);
  }

  @Test
  void aCommitWhoseRecordFailedIsRecordedInTheSnapshot() {
    UserAccount owner = user();
    UUID id = create(owner, "First").id();
    create(owner, "Second");
    anchor.faults(step -> {
      if (step == VaultAnchor.Step.COMMIT)
        throw new IllegalStateException("disk full");
    });
    assertThatThrownBy(() -> vault.update(owner, id,
      new VaultService.UpdateVaultItemRequest("First, renamed", null, null, null, null, null, null)))
      .isInstanceOf(VaultWriteUncertain.class);
    anchor.faults(step -> {
    });
    assertThat(anchored(owner).intent(id)).isPresent();

    compaction.run().orElseThrow();

    AnchorState after = anchored(owner);
    assertThat(after.recordsSinceSnapshot()).isZero();
    assertThat(after.intents()).isEmpty();
    assertThat(after.item(id)).contains(committedState(id));
    assertThat(vault.get(owner, id).label()).isEqualTo("First, renamed");
    // A rollback of the committed row is still caught after compaction.
    jdbc.update("UPDATE vault_items SET label = ? WHERE id = ?", "First", id);
    assertThatThrownBy(() -> vault.get(owner, id)).isInstanceOf(VaultItemUnavailable.class);
  }

  @Test
  void aPendingRecordIsKeptAndResolvedByTheNextWrite() {
    UserAccount owner = user();
    create(owner, "First");
    create(owner, "Second");
    UUID id = UUID.randomUUID();
    anchor.faults(step -> {
      if (step == VaultAnchor.Step.ABORT)
        throw new IllegalStateException("disk full");
    });
    assertThatThrownBy(() -> new TransactionTemplate(transactions).executeWithoutResult(status -> {
      items.save(item(id, owner));
      TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
        @Override
        public void beforeCommit(boolean readOnly) {
          throw new IllegalStateException("refused after step 1");
        }
      });
    })).hasMessage("refused after step 1");
    anchor.faults(step -> {
    });

    compaction.run().orElseThrow();

    AnchorState after = anchored(owner);
    assertThat(after.recordsSinceSnapshot()).isZero();
    assertThat(after.intent(id)).isPresent();
    UUID next = create(owner, "Next").id();
    AnchorState resolved = anchored(owner);
    assertThat(resolved.intents()).isEmpty();
    assertThat(resolved.item(id)).isEmpty();
    assertThat(resolved.item(next)).contains(committedState(next));
  }

  @Test
  void aRunWaitsForAKeyringJobAndSkipsWhenItKeepsRunning() throws Exception {
    UserAccount owner = user();
    create(owner, "First");
    create(owner, "Second");
    create(owner, "Third");
    long sequence = anchored(owner).lastSequence();
    compaction.jobWait(Duration.ofMillis(100));

    holding(lock -> {
      if (!jobs.tryLock())
        throw new IllegalStateException("the keyring job lock is taken");
    }, jobs::unlock, () -> assertThat(compaction.run()).isEmpty());

    assertThat(anchored(owner).lastSequence()).isEqualTo(sequence);
    assertThat(compaction.run()).isPresent();
    assertThat(anchored(owner).recordsSinceSnapshot()).isZero();
  }

  @Test
  void aUserWhoseWriterLockStaysTakenIsLeftForTheNextRun() throws Exception {
    UserAccount owner = user();
    create(owner, "First");
    create(owner, "Second");
    create(owner, "Third");
    long sequence = anchored(owner).lastSequence();
    anchor.lockWait(Duration.ofMillis(50));
    Lock writer = anchor.writerLock();

    holding(lock -> writer.lock(), writer::unlock, () -> {
      VaultAnchor.Compaction result = compaction.run().orElseThrow();
      assertThat(result.busy()).isPositive();
      assertThat(result.compacted()).isZero();
    });

    assertThat(anchored(owner).lastSequence()).isEqualTo(sequence);
    anchor.lockWait(Duration.ofSeconds(30));
    assertThat(compaction.run().orElseThrow().compacted()).isPositive();
    assertThat(anchored(owner).recordsSinceSnapshot()).isZero();
    assertThat(anchored(owner).lastSequence()).isEqualTo(sequence + 1);
  }

  @Test
  void reSigningAndTheKeysLogsNameLeaveABusyUserAndFailClosed() throws Exception {
    UserAccount owner = user();
    create(owner, "First");
    String active = anchored(owner).masterKeyId();
    assertThat(anchor.namedKeys()).containsEntry(owner.getId(), active);
    anchor.lockWait(Duration.ofMillis(50));
    Lock writer = anchor.writerLock();

    // While writes hold the lock, the keys logs name cannot be read, so the keyring keeps every key; a log under
    // another key would be left for a later start or rotation.
    holding(lock -> writer.lock(), writer::unlock, () -> {
      assertThatThrownBy(anchor::namedKeys).hasMessageStartingWith("rollback anchor busy");
      AnchorLog.Resigned busy = anchor.resign();
      assertThat(busy.resigned()).isZero();
      assertThat(busy.left()).as("busy users are left, and counted").isPositive();
    });

    anchor.lockWait(Duration.ofSeconds(30));
    assertThat(anchor.resign()).as("every log already names the active key").isEqualTo(new AnchorLog.Resigned(0, 0));
  }

  @Test
  void aFailedCompactionLeavesTheLogAndWritesGoOn() {
    UserAccount owner = user();
    create(owner, "First");
    create(owner, "Second");
    create(owner, "Third");
    byte[] before = log().fileDigest(owner.getId());
    anchor.faults(step -> {
      if (step == VaultAnchor.Step.COMPACT)
        throw new IllegalStateException("disk full");
    });

    VaultAnchor.Compaction result = compaction.run().orElseThrow();

    assertThat(result.failed()).isPositive();
    assertThat(result.compacted()).isZero();
    assertThat(log().fileDigest(owner.getId())).isEqualTo(before);
    anchor.faults(step -> {
    });
    UUID next = create(owner, "Next").id();
    assertThat(anchored(owner).item(next)).contains(committedState(next));
  }

  /** Runs {@code check} while another thread holds something taken with {@code take} and given back with {@code give}. */
  private static void holding(java.util.function.Consumer<Object> take, Runnable give, Runnable check)
    throws InterruptedException {
    CountDownLatch held = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    Thread holder = new Thread(() -> {
      take.accept(null);
      try {
        held.countDown();
        release.await();
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
      } finally {
        give.run();
      }
    });
    holder.start();
    try {
      assertThat(held.await(10, TimeUnit.SECONDS)).isTrue();
      check.run();
    } finally {
      release.countDown();
      holder.join(10_000);
    }
  }

  private VaultService.VaultItemView create(UserAccount owner, String label) {
    return vault.create(owner, new VaultService.CreateVaultItemRequest(label, "https://example.test/" + label.length(),
      "someone@example.test", null, true, null, null, null));
  }

  private UserAccount user() {
    return users.save(
      TestAccounts.account(UUID.randomUUID(), UUID.randomUUID() + "@example.test", "fixture-hash", Instant.now()));
  }

  private static VaultItem item(UUID id, UserAccount owner) {
    Instant now = Instant.now();
    return new VaultItem(id, owner.getId(), "Rolled back", "https://example.test", "someone@example.test",
      new byte[]{1, 2, 3}, "keynest.default.v1", 1, null, now, 14, now, now);
  }

  private AnchorLog log() {
    return keyring.anchorLog().orElseThrow();
  }

  private AnchorState anchored(UserAccount owner) {
    return log().load(owner.getId()).orElseThrow();
  }

  private AnchorItemState committedState(UUID id) {
    return jdbc.query("SELECT " + VaultAnchorRow.COLUMNS + " FROM vault_items WHERE id = ?",
      (row, number) -> VaultAnchorRow.read(row).state(), id).getFirst();
  }
}
