package dev.keynest.manager.vault;

import dev.keynest.manager.auth.UserAccount;
import dev.keynest.manager.auth.UserAccountRepository;
import dev.keynest.manager.testing.TestAccounts;

import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR-0025 "When it is checked", with the anchor on: every read of an item compares its row with the owner's anchor.
 * Rows put back, written past the anchor, changed, added or removed behind the API's back are refused with a fixed error
 * on reveal, detail, update, delete, export and the duplicate check; lists show them as unavailable instead of hiding
 * them; and one security event names the item and the kind. Rows a read sees from before a concurrent commit, and rows
 * a transaction wrote itself, are not mistaken for a mismatch.
 */
@SpringBootTest(properties = {"keynest.vault.anchor.enabled=true", "keynest.rate-limit.enabled=false",
  "spring.datasource.url=jdbc:h2:mem:anchor-reads-${random.uuid};MODE=PostgreSQL;DB_CLOSE_DELAY=-1"})
@ExtendWith(OutputCaptureExtension.class)
class VaultAnchorReadIntegrationTest {

  private static final String PASSWORD = "Vq7!mZ2#pL9$wX4&kR";

  @Autowired
  VaultService vault;
  @Autowired
  VaultQueryService queries;
  @Autowired
  VaultExportSnapshots exports;
  @Autowired
  VaultItemRepository items;
  @Autowired
  UserAccountRepository users;
  @Autowired
  VaultAnchor anchor;
  @Autowired
  JdbcTemplate jdbc;
  @Autowired
  PlatformTransactionManager transactions;
  @Autowired
  EntityManager em;

  @AfterEach
  void restoreLockWaitAndCheckTheLockWasReleased() {
    anchor.lockWait(Duration.ofSeconds(30));
    anchor.faults(step -> {
    });
    assertThat(anchor.writerLock().isLocked()).isFalse();
  }

  @Test
  void anItemPutBackBehindTheAnchorIsRefusedAndReportedOnce(CapturedOutput output) {
    UserAccount owner = user();
    UUID id = create(owner, "Mail", "mail").id();
    byte[] before = envelope(id);
    vault.update(owner, id, rename("Mail", PASSWORD));
    jdbc.update("UPDATE vault_items SET envelope_bytes = ?, generation = 1 WHERE id = ?", before, id);

    assertThatThrownBy(() -> vault.reveal(owner, id)).isInstanceOf(VaultItemUnavailable.class)
      .hasMessage(VaultItemUnavailable.MESSAGE);
    assertThatThrownBy(() -> vault.get(owner, id)).isInstanceOf(VaultItemUnavailable.class);

    assertThat(events(output, id)).containsExactly("mismatch=older");
    assertThat(output.getAll()).doesNotContain(PASSWORD);
  }

  @Test
  void aRowPutBackAndRestoredBeforeTheRecheckIsStillRefused(CapturedOutput output) {
    UserAccount owner = user();
    UUID id = create(owner, "Mail", "mail").id();
    byte[] before = envelope(id);
    vault.update(owner, id, rename("Mail", PASSWORD));
    byte[] anchored = envelope(id);
    long generation = jdbc.queryForObject("SELECT generation FROM vault_items WHERE id = ?", Long.class, id);
    jdbc.update("UPDATE vault_items SET envelope_bytes = ?, generation = 1 WHERE id = ?", before, id);
    // The writer puts the anchored row back, committed on its own, after the read and before the recheck reads it.
    TransactionTemplate restore = new TransactionTemplate(transactions);
    restore.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    anchor.faults(step -> {
      if (step == VaultAnchor.Step.RECHECK)
        restore.executeWithoutResult(status -> jdbc
          .update("UPDATE vault_items SET envelope_bytes = ?, generation = ? WHERE id = ?", anchored, generation, id));
    });

    assertThatThrownBy(() -> vault.reveal(owner, id)).isInstanceOf(VaultItemUnavailable.class);

    assertThat(events(output, id)).containsExactly("mismatch=older");
    // With the anchored row back, the item is served again.
    anchor.faults(step -> {
    });
    assertThat(vault.reveal(owner, id).password()).isEqualTo(PASSWORD);
  }

  @Test
  void eachKindOfMismatchIsNamed(CapturedOutput output) {
    UserAccount owner = user();
    UUID newer = create(owner, "Newer", "newer").id();
    UUID changed = create(owner, "Changed", "changed").id();
    UUID copied = create(owner, "Copied", "copied").id();
    UUID unknown = UUID.randomUUID();
    jdbc.update("UPDATE vault_items SET generation = generation + 1 WHERE id = ?", newer);
    jdbc.update("UPDATE vault_items SET label = ? WHERE id = ?", "Changed behind the API", changed);
    jdbc.update("INSERT INTO vault_items (id, user_id, label, url, username, envelope_bytes, policy_id, aad_version, "
      + "expires_at, last_rotated_at, notify_before_days, created_at, updated_at, generation) SELECT ?, user_id, label, "
      + "url, username, envelope_bytes, policy_id, aad_version, expires_at, last_rotated_at, notify_before_days, "
      + "created_at, updated_at, generation FROM vault_items WHERE id = ?", unknown, copied);

    for (UUID id : List.of(newer, changed, unknown))
      assertThatThrownBy(() -> vault.get(owner, id)).isInstanceOf(VaultItemUnavailable.class);

    assertThat(events(output, newer)).containsExactly("mismatch=newer");
    assertThat(events(output, changed)).containsExactly("mismatch=changed");
    assertThat(events(output, unknown)).containsExactly("mismatch=unknown");
    assertThat(output.getAll()).doesNotContain("Changed behind the API");
    // The row the unknown one was copied from is still served.
    assertThat(vault.get(owner, copied).label()).isEqualTo("Copied");
  }

  @Test
  void listsMarkAMismatchedItemUnavailableAndKeepTheRest(CapturedOutput output) {
    UserAccount owner = user();
    UUID kept = create(owner, "Kept", "kept").id();
    UUID changed = create(owner, "Changed", "changed").id();
    jdbc.update("UPDATE vault_items SET label = ? WHERE id = ?", "Changed behind the API", changed);

    List<VaultService.VaultItemView> listed = vault.list(owner);
    assertThat(listed).extracting(VaultService.VaultItemView::id).containsExactlyInAnyOrder(kept, changed);
    assertThat(listed).filteredOn(view -> view.id().equals(changed)).singleElement()
      .isEqualTo(VaultService.VaultItemView.unavailable(changed));
    assertThat(listed).filteredOn(view -> view.id().equals(kept)).singleElement()
      .satisfies(view -> assertThat(view.label()).isEqualTo("Kept"))
      .satisfies(view -> assertThat(view.unavailable()).isFalse());

    VaultQueryService.SearchPage page = queries.search(owner, everything());
    assertThat(page.items()).extracting(VaultMetadata::id).containsExactlyInAnyOrder(kept, changed);
    assertThat(page.items()).filteredOn(VaultMetadata::unavailable).singleElement()
      .isEqualTo(VaultMetadata.unavailable(changed));
    assertThat(page.missingItems()).isZero();

    VaultQueryService.Overview overview = queries.overview(owner);
    assertThat(overview.recent()).extracting(VaultMetadata.Summary::id).containsExactlyInAnyOrder(kept, changed);
    assertThat(overview.recent()).filteredOn(VaultMetadata.Summary::unavailable).singleElement()
      .isEqualTo(VaultMetadata.Summary.unavailable(changed));
    assertThat(overview.missingItems()).isZero();

    // Read three times, reported once.
    assertThat(events(output, changed)).containsExactly("mismatch=changed");
    assertThat(events(output, kept)).isEmpty();
  }

  @Test
  void anAnchoredItemWhoseRowIsGoneIsListedAndCounted(CapturedOutput output) {
    UserAccount owner = user();
    UUID kept = create(owner, "Kept", "kept").id();
    UUID gone = create(owner, "Gone", "gone").id();
    jdbc.update("DELETE FROM vault_items WHERE id = ?", gone);

    assertThat(vault.list(owner)).extracting(VaultService.VaultItemView::id).containsExactlyInAnyOrder(kept, gone);
    assertThat(vault.list(owner)).filteredOn(VaultService.VaultItemView::unavailable).singleElement()
      .isEqualTo(VaultService.VaultItemView.unavailable(gone));
    assertThat(queries.search(owner, everything()).missingItems()).isEqualTo(1);
    assertThat(queries.overview(owner).missingItems()).isEqualTo(1);
    assertThat(events(output, gone)).containsExactly("mismatch=missing");

    // An item deleted through the API is not missing.
    vault.delete(owner, kept);
    assertThat(queries.overview(owner).missingItems()).isEqualTo(1);
  }

  @Test
  void writesToAMismatchedItemAreRefusedAndChangeNothing() {
    UserAccount owner = user();
    UUID id = create(owner, "Changed", "changed").id();
    jdbc.update("UPDATE vault_items SET label = ? WHERE id = ?", "Changed behind the API", id);

    assertThatThrownBy(() -> vault.update(owner, id, rename("Renamed", null))).isInstanceOf(VaultItemUnavailable.class);
    assertThatThrownBy(() -> vault.delete(owner, id)).isInstanceOf(VaultItemUnavailable.class);

    assertThat(jdbc.queryForObject("SELECT label FROM vault_items WHERE id = ?", String.class, id))
      .isEqualTo("Changed behind the API");
  }

  @Test
  void aMismatchedRowBlocksTheDuplicateCheck() {
    UserAccount owner = user();
    UUID id = create(owner, "Changed", "same").id();
    // A plain column the anchor covers: an edited sealed detail would make the row unreadable instead (ADR-0035).
    jdbc.update("UPDATE vault_items SET notify_before_days = ? WHERE id = ?", 99, id);
    long before = items.count();

    assertThatThrownBy(() -> create(owner, "Another", "same")).isInstanceOf(VaultItemUnavailable.class);
    assertThat(items.count()).isEqualTo(before);
    // A different username and URL do not meet the mismatched row.
    create(owner, "Other", "other");
    assertThat(items.count()).isEqualTo(before + 1);
  }

  @Test
  void anExportThatMeetsAMismatchedItemIsRefused() {
    UserAccount owner = user();
    UUID id = create(owner, "Changed", "changed").id();
    var selection = new VaultExportSelection(VaultExportSelection.Scope.ALL, List.of());
    assertThat(exports.preview(owner, selection).itemCount()).isEqualTo(1);
    jdbc.update("UPDATE vault_items SET label = ? WHERE id = ?", "Changed behind the API", id);

    assertThatThrownBy(() -> exports.preview(owner, selection)).isInstanceOfSatisfying(VaultExportFailure.class,
      failure -> assertThat(failure.code()).isEqualTo(VaultExportFailure.Code.EXPORT_DATA_UNAVAILABLE));
  }

  @Test
  void aReadThatCannotTakeTheWriterLockForItsRecheckIsRefused(CapturedOutput output) throws Exception {
    UserAccount owner = user();
    UUID id = create(owner, "Changed", "changed").id();
    jdbc.update("UPDATE vault_items SET label = ? WHERE id = ?", "Changed behind the API", id);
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
      assertThatThrownBy(() -> vault.get(owner, id)).isInstanceOf(VaultAnchorUnavailable.class)
        .hasMessage(VaultAnchorUnavailable.READ_MESSAGE);
      assertThat(events(output, id)).isEmpty();
    } finally {
      release.countDown();
      holder.join(10_000);
    }
  }

  @Test
  void aReadWhoseSnapshotPredatesACommitIsNotAMismatch(CapturedOutput output) throws Exception {
    UserAccount owner = user();
    UUID id = create(owner, "Before", "snapshot").id();
    TransactionTemplate snapshot = new TransactionTemplate(transactions);
    snapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    snapshot.setReadOnly(true);

    AtomicReference<Throwable> failed = new AtomicReference<>();
    String seen = snapshot.execute(status -> {
      // Fix the snapshot, then commit a rename from another thread before the item is loaded.
      jdbc.queryForObject("SELECT COUNT(*) FROM vault_items WHERE id = ?", Long.class, id);
      Thread writer = new Thread(() -> {
        try {
          vault.update(owner, id, rename("After", null));
        } catch (RuntimeException failure) {
          failed.set(failure);
        }
      });
      writer.start();
      try {
        writer.join(10_000);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
      }
      return vault.get(owner, id).label();
    });

    assertThat(failed.get()).isNull();
    // The snapshot predates the rename, so the read went through the recheck and was served.
    assertThat(seen).isEqualTo("Before");
    assertThat(vault.get(owner, id).label()).isEqualTo("After");
    assertThat(events(output, id)).isEmpty();
  }

  @Test
  void rowsATransactionWroteItselfAreServedBeforeItCommits(CapturedOutput output) {
    UserAccount owner = user();
    UUID id = create(owner, "Original", "own").id();
    UUID added = UUID.randomUUID();

    String label = new TransactionTemplate(transactions).execute(status -> {
      // ADR-0035 §1: a rename is sealed with the next password envelope, as the API writes it.
      vault.update(owner, id, rename("Renamed in this transaction", null));
      Instant now = Instant.now();
      items.save(new VaultItem(added, owner.getId(), "Added", "https://example.test/added", "added@example.test",
        new byte[]{1, 2, 3}, "keynest.default.v1", 1, null, now, 14, now, now));
      em.flush();
      em.clear();
      assertThat(items.findById(added)).isPresent();
      return items.findById(id).orElseThrow().getLabel();
    });

    assertThat(label).isEqualTo("Renamed in this transaction");
    assertThat(vault.get(owner, id).label()).isEqualTo("Renamed in this transaction");
    assertThat(events(output, id)).isEmpty();
    assertThat(events(output, added)).isEmpty();
  }

  @Test
  void anotherUsersItemsAreUnaffected() {
    UserAccount owner = user();
    UserAccount other = user();
    UUID changed = create(owner, "Changed", "changed").id();
    UUID theirs = create(other, "Theirs", "theirs").id();
    jdbc.update("UPDATE vault_items SET label = ? WHERE id = ?", "Changed behind the API", changed);

    assertThat(vault.reveal(other, theirs).password()).isNotBlank();
    assertThat(vault.list(other)).extracting(VaultService.VaultItemView::unavailable).containsOnly(false);
    assertThat(queries.search(other, everything()).missingItems()).isZero();
  }

  private List<String> events(CapturedOutput output, UUID id) {
    return output.getAll().lines()
      .filter(line -> line.contains("action=VAULT_ANCHOR_MISMATCH") && line.contains("item_id=" + id))
      .map(line -> line.substring(line.indexOf("mismatch="))).toList();
  }

  private VaultService.VaultItemView create(UserAccount owner, String label, String login) {
    return vault.create(owner, new VaultService.CreateVaultItemRequest(label, "https://example.test/" + login,
      login + "@example.test", null, true, null, null, null));
  }

  private static VaultService.UpdateVaultItemRequest rename(String label, String password) {
    return new VaultService.UpdateVaultItemRequest(label, null, null, password, null, null, null);
  }

  private static VaultQueryService.SearchRequest everything() {
    return new VaultQueryService.SearchRequest(0, 50, null, null, null, null, null);
  }

  private byte[] envelope(UUID id) {
    return jdbc.queryForObject("SELECT envelope_bytes FROM vault_items WHERE id = ?", byte[].class, id);
  }

  private UserAccount user() {
    return users.save(
      TestAccounts.account(UUID.randomUUID(), UUID.randomUUID() + "@example.test", "fixture-hash", Instant.now()));
  }
}
