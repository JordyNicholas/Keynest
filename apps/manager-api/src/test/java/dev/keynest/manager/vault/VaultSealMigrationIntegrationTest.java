package dev.keynest.manager.vault;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.keynest.manager.keyring.VaultFloors;
import dev.keynest.manager.auth.AuthService;
import dev.keynest.manager.auth.UserAccount;
import dev.keynest.manager.auth.UserAccountRepository;
import dev.keynest.manager.config.VaultKeyProperties;
import dev.keynest.manager.policy.AccountPasswordPolicyService;
import dev.keynest.manager.testing.TestAccounts;
import dev.keynest.seal.KeynestSeal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * ADR-0024 §5 migration: legacy {@code policyId} rows and item AAD v1 rows move to Seal v2 with item AAD v2 (ADR-0025
 * §1) in bounded
 * batches, progress survives a restart, failures are counted and retried, and migrated rows still reveal. The
 * scheduler stays off: batches are driven directly. A database of its own keeps the pending counts exact.
 */
// Legacy rows exist only with the environment key: the keyring stays off (ADR-0026 keyring-off mode).
@SpringBootTest(properties = {"keynest.rate-limit.enabled=false", "keynest.keyring.enabled=false",
  "keynest.vault.seal-format=v2", "keynest.vault.seal-migration.batch-size=2",
  "spring.datasource.url=jdbc:h2:mem:seal-migration;MODE=PostgreSQL;DB_CLOSE_DELAY=-1"})
class VaultSealMigrationIntegrationTest {
  private static final String ACCOUNT = "Synthetic master passphrase!42";
  @Autowired
  private VaultFloors floors;
  @Autowired
  private dev.keynest.manager.auth.secondfactor.SecondFactorKeys secondFactorKeys;
  @Autowired
  TestAccounts accounts;
  @Autowired
  AuthService auth;
  @Autowired
  VaultService vault;
  @Autowired
  VaultItemRepository items;
  @Autowired
  VaultKeyProperties keys;
  @Autowired
  AccountPasswordPolicyService policies;
  @Autowired
  VaultSealMigrator migrator;
  @Autowired
  JdbcTemplate jdbc;
  @Autowired
  UserAccountRepository users;
  @Autowired
  TransactionTemplate transactions;
  private final KeynestSeal seal = new KeynestSeal();
  private UserAccount owner;

  @BeforeEach
  void clean() {
    items.deleteAll();
    owner = auth
      .requireUser("Bearer " + accounts.register("migrate-" + UUID.randomUUID() + "@example.invalid", ACCOUNT).token());
  }

  private byte[] key() {
    return HexFormat.of().parseHex(keys.getKeyHex());
  }

  private byte[] legacyEnvelope(String secret) {
    return seal.seal(secret.getBytes(StandardCharsets.UTF_8), key(), keys.getKeyId(),
      "keynest.default.v1".getBytes(StandardCharsets.UTF_8)).toBytes();
  }

  private UUID legacy(String secret) {
    return save(UUID.randomUUID(), legacyEnvelope(secret), "keynest.default.v1", null);
  }

  private UUID itemV1(String secret, boolean v2) {
    UUID id = UUID.randomUUID();
    String policy = policies.effective(owner).id();
    byte[] aad = VaultItemAad.itemV1(owner.getId(), id, policy);
    byte[] plaintext = secret.getBytes(StandardCharsets.UTF_8);
    return save(id,
      v2
        ? seal.sealV2(plaintext, key(), keys.getKeyId(), aad).toBytes()
        : seal.seal(plaintext, key(), keys.getKeyId(), aad).toBytes(),
      policy, VaultItemAad.VERSION_ITEM_V1);
  }

  /** A row already on its target: Seal v2 with item AAD v2 for generation 1. */
  private UUID current(String secret) {
    UUID id = UUID.randomUUID();
    String policy = policies.effective(owner).id();
    byte[] aad = VaultItemAad.itemV2(owner.getId(), id, policy, 1);
    return save(id, seal.sealV2(secret.getBytes(StandardCharsets.UTF_8), key(), keys.getKeyId(), aad).toBytes(), policy,
      VaultItemAad.VERSION_ITEM_V2);
  }

  private UUID save(UUID id, byte[] envelope, String policy, Integer aadVersion) {
    Instant now = Instant.now();
    items.save(new VaultItem(id, owner.getId(), "Synthetic " + id, null, null, envelope, policy, aadVersion, null, now,
      14, now, now));
    return id;
  }

  private VaultSealMigration freshRunner() {
    // A new instance has no in-memory cursor, like a restarted API.
    return new VaultSealMigration(items, migrator, vault, keys, secondFactorKeys, floors);
  }

  private List<VaultSealMigration.Batch> runPass(VaultSealMigration runner) {
    List<VaultSealMigration.Batch> batches = new ArrayList<>();
    VaultSealMigration.Batch batch;
    do {
      batch = runner.runBatch();
      batches.add(batch);
      assertThat(batches).as("a pass must end").hasSizeLessThan(100);
    } while (!batch.passComplete());
    return batches;
  }

  @Test
  void legacyAndItemV1RowsMoveToV2WithItemAadV2AndStillReveal() {
    UUID legacy = legacy("legacy-Secret-1!");
    UUID v1 = itemV1("itemv1-Secret-2@", false);
    UUID v2 = itemV1("itemv2-Secret-3#", true);
    UUID done = current("current-Secret-5%");
    assertThat(items.countSealMigrationPending()).isEqualTo(3);

    var batches = runPass(freshRunner());
    assertThat(batches).allSatisfy(batch -> assertThat(batch.visited()).isLessThanOrEqualTo(2));
    assertThat(batches.stream().mapToInt(VaultSealMigration.Batch::migrated).sum()).isEqualTo(3);
    assertThat(batches.getLast().remaining()).isZero();
    assertThat(items.countSealMigrationPending()).isZero();

    for (UUID id : List.of(legacy, v1, v2, done)) {
      VaultItem row = items.findById(id).orElseThrow();
      assertThat(row.getEnvelopeBytes()[0]).isEqualTo((byte) 2);
      assertThat(row.getSealVersion()).isEqualTo((short) 2);
      // ADR-0035: the migration writes the target format with the item's metadata sealed, on item AAD v3; the row that
      // was already on its target keeps item AAD v2 and plain metadata for the metadata job.
      assertThat(row.getAadVersion())
        .isEqualTo(id.equals(done) ? VaultItemAad.VERSION_ITEM_V2 : VaultItemAad.VERSION_ITEM_V3);
    }
    // Each rewrite is a new generation; the row already on its target is untouched.
    assertThat(items.findById(v2).orElseThrow().getGeneration()).isEqualTo(2);
    assertThat(items.findById(done).orElseThrow().getGeneration()).isEqualTo(1);
    assertThat(vault.reveal(owner, legacy).password()).isEqualTo("legacy-Secret-1!");
    assertThat(vault.reveal(owner, v1).password()).isEqualTo("itemv1-Secret-2@");
    assertThat(vault.reveal(owner, v2).password()).isEqualTo("itemv2-Secret-3#");
    // The migrated legacy row is now bound to its item: moved to another item it no longer opens.
    UUID other = current("other-Secret-4$");
    VaultItem target = items.findById(other).orElseThrow();
    target.setEnvelopeBytes(items.findById(legacy).orElseThrow().getEnvelopeBytes());
    items.save(target);
    assertThatThrownBy(() -> vault.reveal(owner, other)).isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void progressLivesInTheRowsSoARestartContinuesWithoutRedoingWork() {
    List<UUID> ids = new ArrayList<>();
    for (int i = 0; i < 5; i++)
      ids.add(legacy("restart-Secret-" + i + "!"));
    VaultSealMigration first = freshRunner();
    var batch = first.runBatch();
    assertThat(batch.migrated()).isEqualTo(2);
    assertThat(batch.passComplete()).isFalse();
    assertThat(items.countSealMigrationPending()).isEqualTo(3);

    // "Restart": a new runner starts from the beginning of the pending set, which no longer holds migrated rows.
    var batches = runPass(freshRunner());
    assertThat(batches.stream().mapToInt(VaultSealMigration.Batch::migrated).sum()).isEqualTo(3);
    assertThat(batches.stream().mapToInt(VaultSealMigration.Batch::visited).sum()).isEqualTo(3);
    assertThat(items.countSealMigrationPending()).isZero();
    for (int i = 0; i < ids.size(); i++)
      assertThat(vault.reveal(owner, ids.get(i)).password()).isEqualTo("restart-Secret-" + i + "!");
  }

  @Test
  void aRowThatDoesNotOpenIsCountedSkippedAndRetried() {
    // Pinned IDs: the broken row sorts first, so the pass must move past a failure to reach the good row.
    UUID good = save(UUID.fromString("ffffffff-0000-4000-8000-000000000002"), legacyEnvelope("good-Secret-1!"),
      "keynest.default.v1", null);
    byte[] wrongKey = new byte[32];
    UUID broken = save(UUID.fromString("00000000-0000-4000-8000-000000000001"),
      seal.seal("x".getBytes(StandardCharsets.UTF_8), wrongKey, keys.getKeyId(), new byte[0]).toBytes(),
      "keynest.default.v1", null);
    byte[] before = items.findById(broken).orElseThrow().getEnvelopeBytes().clone();

    var batches = runPass(freshRunner());
    assertThat(batches.stream().mapToInt(VaultSealMigration.Batch::failed).sum()).isEqualTo(1);
    assertThat(batches.getLast().remaining()).isEqualTo(1);
    assertThat(items.findById(good).orElseThrow().getSealVersion()).isEqualTo((short) 2);
    VaultItem stillBroken = items.findById(broken).orElseThrow();
    assertThat(stillBroken.getEnvelopeBytes()).isEqualTo(before);
    assertThat(stillBroken.getAadVersion()).isNull();

    // A later pass retries it and fails the same way, without touching it.
    var retry = runPass(freshRunner());
    assertThat(retry.stream().mapToInt(VaultSealMigration.Batch::failed).sum()).isEqualTo(1);
    assertThat(items.findById(broken).orElseThrow().getEnvelopeBytes()).isEqualTo(before);
  }

  @Test
  @ExtendWith(OutputCaptureExtension.class)
  void rowsWithoutARecordedFormatAreClassifiedFromTheirBytes(CapturedOutput output) {
    UUID v2 = current("recorded-Secret-1!");
    jdbc.update("update vault_items set seal_version = null where id = ?", v2);
    assertThat(items.countSealMigrationPending()).isEqualTo(1);
    byte[] before = items.findById(v2).orElseThrow().getEnvelopeBytes().clone();
    var batches = runPass(freshRunner());
    assertThat(batches.stream().mapToInt(VaultSealMigration.Batch::migrated).sum()).isZero();
    VaultItem row = items.findById(v2).orElseThrow();
    assertThat(row.getSealVersion()).isEqualTo((short) 2);
    // Already v2 on item AAD v2: recorded, not re-encrypted.
    assertThat(row.getEnvelopeBytes()).isEqualTo(before);
    assertThat(items.countSealMigrationPending()).isZero();
    // The line step 5 of the local smoke run (docs/operators/seal-format.md) waits for: a fresh start reports its first
    // pass even when it re-encrypted nothing.
    assertThat(output).contains("Seal v2 migration complete: 0 rows migrated in the last pass, none pending.");
  }

  @Test
  void aUserEditAfterMigrationKeepsTheRowCurrent() {
    UUID id = legacy("edit-Secret-1!");
    runPass(freshRunner());
    vault.update(owner, id,
      new VaultService.UpdateVaultItemRequest(null, null, null, "aB2#mangoC3$deF4%", null, null, null, null));
    VaultItem row = items.findById(id).orElseThrow();
    assertThat(row.getSealVersion()).isEqualTo((short) 2);
    assertThat(row.getAadVersion()).isEqualTo(VaultItemAad.VERSION_ITEM_V3);
    assertThat(items.countSealMigrationPending()).isZero();
    assertThat(vault.reveal(owner, id).password()).isEqualTo("aB2#mangoC3$deF4%");
  }

  @Test
  void aDeletedRowIsGone() {
    UUID id = legacy("gone-Secret-1!");
    items.deleteById(id);
    assertThat(migrator.migrate(id)).isEqualTo(VaultSealMigrator.Outcome.GONE);
  }

  @Test
  void aStaleRecordedFormatIsRepairedSoTheRowLeavesThePendingSet() {
    UUID v2 = current("stale-Secret-1!");
    jdbc.update("update vault_items set seal_version = 1 where id = ?", v2);
    byte[] before = items.findById(v2).orElseThrow().getEnvelopeBytes().clone();
    assertThat(items.countSealMigrationPending()).isEqualTo(1);
    runPass(freshRunner());
    VaultItem row = items.findById(v2).orElseThrow();
    assertThat(row.getSealVersion()).isEqualTo((short) 2);
    assertThat(row.getEnvelopeBytes()).isEqualTo(before);
    assertThat(items.countSealMigrationPending()).isZero();
  }

  @Test
  void aConcurrentEditHoldingTheOwnerLockIsNeverOverwritten() throws Exception {
    UUID id = legacy("old-Secret-1!");
    var locked = new CountDownLatch(1);
    var editor = Executors.newSingleThreadExecutor();
    try {
      Future<?> edit = editor.submit(() -> transactions.executeWithoutResult(status -> {
        users.findForPolicyUpdate(owner.getId()).orElseThrow();
        locked.countDown();
        try {
          Thread.sleep(500);
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
        }
        vault.update(owner, id,
          new VaultService.UpdateVaultItemRequest(null, null, null, "aB2#kiwiC3$deF4%", null, null, null, null));
      }));
      assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();
      // Blocks on the owner lock until the edit commits, then sees the edited row.
      assertThat(migrator.migrate(id)).isEqualTo(VaultSealMigrator.Outcome.ALREADY_CURRENT);
      edit.get(10, TimeUnit.SECONDS);
    } finally {
      editor.shutdownNow();
    }
    assertThat(vault.reveal(owner, id).password()).isEqualTo("aB2#kiwiC3$deF4%");
    assertThat(items.findById(id).orElseThrow().getSealVersion()).isEqualTo((short) 2);
  }
}
