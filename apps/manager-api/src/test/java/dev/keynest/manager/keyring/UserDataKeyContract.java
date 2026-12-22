package dev.keynest.manager.keyring;

import dev.keynest.manager.auth.AuthService;
import dev.keynest.manager.auth.UserAccount;
import dev.keynest.manager.testing.TestAccounts;
import dev.keynest.manager.vault.VaultService;
import dev.keynest.seal.KeynestSeal;
import dev.keynest.seal.SealFormat;
import dev.keynest.seal.SealV2Envelope;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Per-user data keys on a new installation with the keyring on (ADR-0026 §1 and §4), against H2 and PostgreSQL: one
 * active key per user, created on the first write and counted per encryption; reads resolve a data key only within the
 * item's own user; the key rotates at the threshold; account deletion removes the keys; nothing is logged.
 */
@ExtendWith(OutputCaptureExtension.class)
abstract class UserDataKeyContract {

  /** Whether the rollback anchor (ADR-0025) is on, so it checks reads before the data key does. */
  boolean anchored() {
    return false;
  }

  private static final String PASSPHRASE = "Synthetic master passphrase!42";

  @Autowired
  private VaultService vault;
  @Autowired
  private VaultKeys keys;
  @Autowired
  private KeyringRuntime runtime;
  @Autowired
  private TestAccounts accounts;
  @Autowired
  private AuthService auth;
  @Autowired
  private JdbcTemplate jdbc;
  @Autowired
  private KeynestSeal seal;
  @Autowired
  private PlatformTransactionManager transactions;

  @Test
  void newItemsUseTheUsersOneDataKeyAsSealV2(CapturedOutput output) {
    assertThat(runtime.dataKeyWrites()).isTrue();
    assertThat(keys.dataKeyWrites()).isTrue();
    UserAccount owner = newUser();
    UUID first = create(owner, "First", "dK7#firstSecretWord$9");
    UUID second = create(owner, "Second", "dK8#secondSecretWord$9");

    String keyId = envelopeKeyId(first);
    assertThat(KeyringKeyIds.isDataKeyId(keyId)).isTrue();
    assertThat(envelopeKeyId(second)).isEqualTo(keyId);
    List<Map<String, Object>> rows = dataKeyRows(owner.getId());
    assertThat(rows).hasSize(1);
    assertThat(rows.get(0)).containsEntry("DATA_KEY_ID", keyId).containsEntry("STATE", "active");
    // Two items, each sealing its password and its metadata (ADR-0035 §1).
    assertThat(((Number) rows.get(0).get("ENCRYPTION_COUNT")).longValue()).isEqualTo(4);
    assertThat(rows.get(0).get("MASTER_KEY_ID")).isEqualTo(runtime.keyring().orElseThrow().active().id());
    assertThat(vault.reveal(owner, first).password()).isEqualTo("dK7#firstSecretWord$9");
    assertThat(vault.reveal(owner, second).password()).isEqualTo("dK8#secondSecretWord$9");
    assertThat(output).doesNotContain("dK7#firstSecretWord$9").doesNotContain("dK8#secondSecretWord$9");
  }

  @Test
  void concurrentFirstWritesCreateExactlyOneActiveKey() throws Exception {
    UserAccount owner = newUser();
    int writers = 6;
    CountDownLatch start = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(writers);
    try {
      List<Future<UUID>> created = new ArrayList<>();
      for (int i = 0; i < writers; i++) {
        int n = i;
        Callable<UUID> write = () -> {
          start.await();
          return create(owner, "Concurrent " + n, "cW7#concurrentSecret$" + "abcdef".charAt(n) + "9");
        };
        created.add(pool.submit(write));
      }
      start.countDown();
      List<String> keyIds = new ArrayList<>();
      for (Future<UUID> item : created)
        keyIds.add(envelopeKeyId(item.get(60, TimeUnit.SECONDS)));
      assertThat(keyIds).containsOnly(keyIds.get(0));
    } finally {
      pool.shutdownNow();
    }
    List<Map<String, Object>> rows = dataKeyRows(owner.getId());
    assertThat(rows).hasSize(1);
    // Each item write seals its password and its metadata under the key (ADR-0035 §1).
    assertThat(((Number) rows.get(0).get("ENCRYPTION_COUNT")).longValue()).isEqualTo(2L * writers);
  }

  @Test
  void anItemNamingAnotherUsersDataKeyIsRefused() {
    UserAccount alice = newUser();
    UserAccount bob = newUser();
    UUID aliceItem = create(alice, "Alice", "aZ7#firstUserSecret$9");
    UUID bobItem = create(bob, "Bob", "bZ7#secondUserSecret$9");
    byte[] aliceEnvelope = jdbc.queryForObject("SELECT envelope_bytes FROM vault_items WHERE id = ?", byte[].class,
      aliceItem);
    jdbc.update("UPDATE vault_items SET envelope_bytes = ? WHERE id = ?", aliceEnvelope, bobItem);

    if (anchored())
      // ADR-0025: the swapped envelope differs from the anchor, which refuses the read before the key is looked up.
      assertThatThrownBy(() -> vault.reveal(bob, bobItem))
        .isInstanceOf(dev.keynest.manager.vault.VaultItemUnavailable.class);
    else
      assertThatThrownBy(() -> vault.reveal(bob, bobItem)).isInstanceOf(DataKeyWrapFailure.class)
        .hasMessage("data key refused: unknown data key");
    assertThat(vault.reveal(alice, aliceItem).password()).isEqualTo("aZ7#firstUserSecret$9");
  }

  @Test
  void anEnvelopeNamingAKeyOfTheWrongKindOrAnUnknownDataKeyIsRefused() {
    UserAccount owner = newUser();
    create(owner, "Owner", "oW7#ownerSecret$9");
    String activeMaster = runtime.keyring().orElseThrow().active().id();

    assertThatThrownBy(() -> keys.forRead(owner.getId(), envelope(activeMaster))).isInstanceOf(DataKeyWrapFailure.class)
      .hasMessage("data key refused: wrong key kind");
    assertThatThrownBy(() -> keys.forRead(owner.getId(), envelope("dk:not-hex"))).isInstanceOf(DataKeyWrapFailure.class)
      .hasMessage("data key refused: wrong key kind");
    assertThatThrownBy(() -> keys.forRead(owner.getId(), envelope("dk:" + "0f".repeat(16))))
      .isInstanceOf(DataKeyWrapFailure.class).hasMessage("data key refused: unknown data key");
  }

  @Test
  void deletingAnAccountRemovesItsDataKeys() {
    UserAccount owner = newUser();
    create(owner, "Owner", "dE7#removedSecret$9");
    assertThat(dataKeyRows(owner.getId())).hasSize(1);

    jdbc.update("DELETE FROM users WHERE id = ?", owner.getId());

    assertThat(dataKeyRows(owner.getId())).isEmpty();
  }

  @Test
  void theWriteThatCrossesTheThresholdUsesTheNextKeyAndOldItemsStayReadable(CapturedOutput output) {
    UserAccount owner = newUser();
    TransactionTemplate tx = new TransactionTemplate(transactions);
    DataKeyCache cache = new DataKeyCache(16, Duration.ofMinutes(10), Clock.systemUTC());
    try (VaultKeys small = VaultKeys.on(runtime.keyring().orElseThrow(), runtime.legacyKey(), true,
      new UserDataKeyStore(jdbc), new DataKeyWrapping(seal), cache, new SecureRandom(), Clock.systemUTC(), 2)) {
      List<String> ids = new ArrayList<>();
      byte[] aad = {1};
      byte[] sealedWithFirst = tx.execute(status -> {
        byte[] sealed = null;
        for (int i = 0; i < 3; i++) {
          try (VaultKeys.WriteKey write = small.forWrite(owner.getId())) {
            assertThat(write.dataKey()).isTrue();
            ids.add(write.keyId());
            if (sealed == null)
              sealed = write.seal(seal, "first".getBytes(StandardCharsets.UTF_8), aad, false);
          }
        }
        return sealed;
      });
      assertThat(ids.get(1)).isEqualTo(ids.get(0));
      assertThat(ids.get(2)).isNotEqualTo(ids.get(0));
      assertThat(dataKeyRows(owner.getId()))
        .extracting(row -> row.get("DATA_KEY_ID") + "/" + row.get("STATE") + "/"
          + ((Number) row.get("ENCRYPTION_COUNT")).longValue())
        .containsExactlyInAnyOrder(ids.get(0) + "/retiring/2", ids.get(2) + "/active/1");
      // The rotation dropped the retired key from the cache; only the new key stays cached.
      assertThat(cache.size()).isEqualTo(1);

      // The application's own cache never saw these keys: the retiring key unwraps from its row and still opens the
      // envelope it sealed, which is Seal v2 although v1 was asked for.
      assertThat(sealedWithFirst[0]).isEqualTo(SealV2Envelope.VERSION_V2);
      byte[] retiring = keys.forRead(owner.getId(), sealedWithFirst);
      byte[] next = keys.forRead(owner.getId(), envelope(ids.get(2)));
      assertThat(seal.open(sealedWithFirst, retiring, aad, EnumSet.allOf(SealFormat.class)))
        .isEqualTo("first".getBytes(StandardCharsets.UTF_8));
      assertThat(next).isNotEqualTo(retiring);
      assertThat(output).doesNotContain(HexFormat.of().formatHex(retiring))
        .doesNotContain(HexFormat.of().formatHex(next));
    }
  }

  @Test
  void aWriteWhoseDataKeyIsWrappedWithAMasterKeyTheKeyringLacksIsRefusedAndNotCounted() {
    UserAccount owner = newUser();
    create(owner, "Wrapped elsewhere", "wE7#wrappedSecret$9");
    KeyringFile other = KeyringFile.generate(new SecureRandom(), Clock.systemUTC().instant(), null);
    TransactionTemplate tx = new TransactionTemplate(transactions);
    try (VaultKeys stranger = VaultKeys.on(other, java.util.Optional.empty(), true, new UserDataKeyStore(jdbc),
      new DataKeyWrapping(seal), new DataKeyCache(16, Duration.ofMinutes(10), Clock.systemUTC()), new SecureRandom(),
      Clock.systemUTC(), VaultKeys.ENCRYPTION_THRESHOLD)) {
      assertThatThrownBy(() -> tx.executeWithoutResult(status -> stranger.forWrite(owner.getId()).close()))
        .isInstanceOfSatisfying(DataKeyWrapFailure.class,
          failure -> assertThat(failure.reason()).isEqualTo(DataKeyWrapFailure.Reason.UNKNOWN_MASTER_KEY));
    } finally {
      other.destroy();
    }
    assertThat(dataKeyRows(owner.getId())).extracting(row -> ((Number) row.get("ENCRYPTION_COUNT")).longValue())
      // One item write seals its password and its metadata under the key (ADR-0035 §1).
      .containsExactly(2L);
  }

  @Test
  void theLegacyFloorIsRefusedWhileTheLegacyKeyIsLoadedAndOtherwiseRefusesOnlyLegacyReads() {
    UserAccount owner = newUser();
    UUID item = create(owner, "Under the floor", "fK7#fenceSecret$9");
    byte[] envelope = jdbc.queryForObject("SELECT envelope_bytes FROM vault_items WHERE id = ?", byte[].class, item);
    byte[] legacyBytes = new byte[32];
    new SecureRandom().nextBytes(legacyBytes);
    LegacyVaultKey legacyKey = new LegacyVaultKey("vault-floor-test", legacyBytes);
    try (VaultKeys withLegacy = VaultKeys.on(runtime.keyring().orElseThrow(), java.util.Optional.of(legacyKey), true,
      new UserDataKeyStore(jdbc), new DataKeyWrapping(seal),
      new DataKeyCache(16, Duration.ofMinutes(10), Clock.systemUTC()), new SecureRandom(), Clock.systemUTC(),
      VaultKeys.ENCRYPTION_THRESHOLD)) {
      assertThatThrownBy(withLegacy::refuseLegacy).isInstanceOf(IllegalStateException.class)
        .hasMessage("keyring refused: the legacy floor is raised but the legacy key is loaded");
    }
    byte[] legacyEnvelope = seal
      .sealV2("legacy".getBytes(StandardCharsets.UTF_8), legacyBytes, "vault-floor-test", new byte[0]).toBytes();
    try (VaultKeys floored = VaultKeys
      .on(runtime.keyring().orElseThrow(), java.util.Optional.empty(), true, new UserDataKeyStore(jdbc),
        new DataKeyWrapping(seal), new DataKeyCache(16, Duration.ofMinutes(10), Clock.systemUTC()), new SecureRandom(),
        Clock.systemUTC(), VaultKeys.ENCRYPTION_THRESHOLD)
      .refuseLegacy()) {
      assertThat(floored.forRead(owner.getId(), envelope)).hasSize(32);
      assertThatThrownBy(() -> floored.forRead(owner.getId(), legacyEnvelope)).isInstanceOfSatisfying(
        DataKeyWrapFailure.class,
        failure -> assertThat(failure.reason()).isEqualTo(DataKeyWrapFailure.Reason.LEGACY_FLOOR));
    }
  }

  @Test
  void dataKeyWritesNeedTheVaultWriteTransaction() {
    UserAccount owner = newUser();
    assertThatThrownBy(() -> keys.forWrite(owner.getId())).isInstanceOf(IllegalStateException.class)
      .hasMessage("data key writes need the vault write transaction");
    assertThat(dataKeyRows(owner.getId())).isEmpty();
  }

  private UserAccount newUser() {
    String token = accounts.register("datakeys-" + UUID.randomUUID() + "@example.invalid", PASSPHRASE).token();
    return auth.requireUser("Bearer " + token);
  }

  private UUID create(UserAccount owner, String label, String password) {
    return vault
      .create(owner, new VaultService.CreateVaultItemRequest(label, null, null, password, false, null, null, 14)).id();
  }

  private String envelopeKeyId(UUID itemId) {
    byte[] envelope = jdbc.queryForObject("SELECT envelope_bytes FROM vault_items WHERE id = ?", byte[].class, itemId);
    assertThat(envelope[0]).isEqualTo(SealV2Envelope.VERSION_V2);
    return SealV2Envelope.fromBytes(envelope).keyId();
  }

  private List<Map<String, Object>> dataKeyRows(UUID userId) {
    List<Map<String, Object>> rows = new ArrayList<>();
    for (Map<String, Object> row : jdbc.queryForList(
      "SELECT data_key_id, master_key_id, state, encryption_count FROM user_data_keys WHERE user_id = ?", userId)) {
      Map<String, Object> upper = new java.util.HashMap<>();
      row.forEach((name, value) -> upper.put(name.toUpperCase(java.util.Locale.ROOT), value));
      rows.add(upper);
    }
    return rows;
  }

  private byte[] envelope(String keyId) {
    byte[] key = new byte[32];
    return seal.sealV2("probe".getBytes(StandardCharsets.UTF_8), key, keyId, new byte[]{1}).toBytes();
  }
}
