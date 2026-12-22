package dev.keynest.manager.vault;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static dev.keynest.manager.vault.VaultExportFailure.Code.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.keynest.manager.auth.*;
import dev.keynest.manager.policy.AccountPasswordPolicyService;
import dev.keynest.manager.security.PasswordHashingService;
import dev.keynest.manager.testing.TestAccounts;
import dev.keynest.manager.vault.export.EncryptedVaultBackup;
import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Retained native-file contracts with typed authority on H2 and a repeatable-read PostgreSQL pool. */
abstract class BrowserNativeExportContract {
  @Autowired
  VaultExportService exports;
  @Autowired
  VaultExportAdmission admission;
  @Autowired
  AuthService auth;
  @Autowired
  TestAccounts accounts;
  @Autowired
  AuthenticatedSessionResolver resolver;
  @Autowired
  UserAccountRepository users;
  @Autowired
  AuthSessionRepository sessions;
  @Autowired
  AccountPasswordPolicyService policies;
  @Autowired
  SessionRevocationTransactions revocations;
  @Autowired
  PasswordChangeTransactions replacements;
  @Autowired
  JdbcTemplate jdbc;
  @Autowired
  PlatformTransactionManager manager;
  @Autowired
  Clock clock;
  @MockitoSpyBean
  VaultService vault;
  @MockitoSpyBean
  VaultExportSnapshots snapshots;
  @MockitoSpyBean
  PasswordHashingService passwords;
  @MockitoSpyBean
  EncryptedVaultBackup backups;
  @MockitoSpyBean
  dev.keynest.seal.PasswordHasher hasher;
  @Autowired
  VaultItemRepository items;
  AuthService.AuthResponse bearer;
  AuthService.AuthResponse foreign;
  AuthenticatedSession browser;
  String accountPassword;
  String backupPhrase;
  UUID first;
  UUID second;
  UUID foreignItem;
  final VaultExportSelection all = new VaultExportSelection(VaultExportSelection.Scope.ALL, List.of());

  @BeforeEach
  void isolatedState() {
    for (String table : new String[]{"browser_csrf_sessions", "browser_csrf_bootstraps", "browser_csrf_admissions",
      "browser_csrf_clients", "verification_delivery_jobs", "verification_challenges", "verification_admissions",
      "verification_client_events", "verification_recipients", "verification_clients", "expiry_notification_outbox",
      "vault_items", "auth_sessions", "users"})
      jdbc.update("DELETE FROM " + table);
    accountPassword = UUID.randomUUID() + "Aa1!";
    backupPhrase = UUID.randomUUID() + "Bb2@";
    bearer = committed()
      .execute(tx -> accounts.register("export-" + UUID.randomUUID() + "@example.invalid", accountPassword));
    foreign = committed()
      .execute(tx -> accounts.register("other-" + UUID.randomUUID() + "@example.invalid", UUID.randomUUID() + "Aa1!"));
    String digest = SessionTokenDigest.digest(UUID.randomUUID().toString());
    sessions.saveAndFlush(ExportSessionFixture.row(UUID.randomUUID(), bearer.userId(), digest,
      clock.instant().plusSeconds(600), clock.instant()));
    browser = resolver.resolve(digest, SessionTransport.BROWSER_COOKIE).orElseThrow();
    var owner = users.findById(browser.ownerId()).orElseThrow();
    first = add(owner, "First 雪", "first");
    second = add(owner, "Second", null);
    foreignItem = add(users.findById(foreign.userId()).orElseThrow(), "Foreign", null);
    clearInvocations(vault, backups, passwords, snapshots, hasher);
  }

  @Test
  void previewIsSecretFreeAndBothNativeSelectionsRoundTripWithoutChangingSourceState() throws Exception {
    var owner = users.findById(browser.ownerId()).orElseThrow();
    String hash = owner.getPasswordHash();
    byte[] original = items.findById(first).orElseThrow().getEnvelopeBytes().clone();
    var preview = exports.previewBrowser(browser, all);
    assertThat(preview.itemCount()).isEqualTo(2);
    verify(vault, never()).openPassword(any());
    verify(backups, never()).encrypt(any(), any());
    verify(passwords, never()).verifyAndClear(any(), any(), any());
    var one = new VaultExportSelection(VaultExportSelection.Scope.SELECTED, List.of(first));
    String expected = vault.reveal(owner, first).password();
    for (var selection : List.of(all, one)) {
      var reviewed = exports.previewBrowser(browser, selection);
      byte[] file = download(browser, selection, reviewed.snapshot(), accountPassword, backupPhrase);
      JsonNode opened = null;
      try {
        opened = new EncryptedVaultBackup().decrypt(file, backupPhrase.toCharArray());
        assertThat(opened.path("items").size()).isEqualTo(selection == all ? 2 : 1);
        boolean matched = false;
        for (JsonNode row : opened.path("items")) {
          if (row.path("id").asText().equals(first.toString()))
            matched = row.path("password").asText().equals(expected) && row.path("label").asText().equals("First 雪")
              && row.path("username").asText().equals("first");
          assertThat(!row.has("userId") && !row.has("envelopeBytes") && !row.has("passwordHash")).isTrue();
        }
        assertThat(matched && opened.path("accountPolicy").path("id").asText().equals("keynest.default.v1")).isTrue();
      } finally {
        Arrays.fill(file, (byte) 0);
        if (opened instanceof ObjectNode node)
          node.removeAll();
      }
    }
    assertThat(Arrays.equals(original, items.findById(first).orElseThrow().getEnvelopeBytes())).isTrue();
    assertThat(users.findById(browser.ownerId()).orElseThrow().getPasswordHash().equals(hash)).isTrue();
    assertThat(sessions.count()).isEqualTo(3);
    assertThat(auth.requireUser(foreign.token()).getId().equals(foreign.userId())).isTrue();
  }

  @Test
  void missingAndMixedOwnerSelectionsAreAllOrNothingBeforeOpeningAnyPassword() {
    for (List<UUID> selected : List.of(List.of(UUID.randomUUID()), List.of(first, foreignItem))) {
      var selection = new VaultExportSelection(VaultExportSelection.Scope.SELECTED, selected);
      assertThat(code(() -> exports.previewBrowser(browser, selection))).isEqualTo(EXPORT_SELECTION_UNAVAILABLE);
      char[] account = accountPassword.toCharArray(), phrase = backupPhrase.toCharArray();
      assertThat(code(() -> exports.downloadBrowser(browser, selection, "0".repeat(64), account, phrase, bytes -> {
        throw new AssertionError();
      }))).isEqualTo(EXPORT_SELECTION_UNAVAILABLE);
      assertThat(cleared(account) && cleared(phrase)).isTrue();
    }
    verify(vault, never()).openPassword(any());
    verify(backups, never()).encrypt(any(), any());
  }

  @Test
  void changedMetadataPolicyAndCiphertextMarkersRefuseBeforeDecryption() {
    for (int change = 0; change < 3; change++) {
      String marker = exports.previewBrowser(browser, all).snapshot();
      if (change == 0)
        // ADR-0035: the label is sealed, so it changes through the API (a database edit makes the row unreadable).
        vault.update(users.findById(browser.ownerId()).orElseThrow(), first, new VaultService.UpdateVaultItemRequest(
          "changed-" + UUID.randomUUID(), null, null, null, null, null, null, null));
      else if (change == 1) {
        var owner = users.findById(browser.ownerId()).orElseThrow();
        policies.update(owner, new AccountPasswordPolicyService.Settings("custom", policies.inspect(owner).rules()));
      } else {
        byte[] changed = items.findById(first).orElseThrow().getEnvelopeBytes().clone();
        changed[changed.length - 1] ^= 1;
        jdbc.update("UPDATE vault_items SET envelope_bytes=? WHERE id=?", changed, first);
      }
      assertThat(code(() -> exports.downloadBrowser(browser, all, marker, accountPassword.toCharArray(),
        backupPhrase.toCharArray(), bytes -> {
          throw new AssertionError();
        }))).isEqualTo(EXPORT_CHANGED);
    }
    verify(vault, never()).openPassword(any());
    verify(backups, never()).encrypt(any(), any());
  }

  @Test
  void emptyExcessiveAndMalformedCiphertextRefuseBeforeOpeningPasswords() {
    jdbc.update("UPDATE vault_items SET envelope_bytes=? WHERE id=?", new byte[8193], first);
    assertThat(code(() -> exports.previewBrowser(browser, all))).isEqualTo(EXPORT_DATA_UNAVAILABLE);
    jdbc.update("DELETE FROM vault_items WHERE user_id=?", browser.ownerId());
    assertThat(code(() -> exports.previewBrowser(browser, all))).isEqualTo(EXPORT_EMPTY);
    first = add(users.findById(browser.ownerId()).orElseThrow(), "Bounded", null);
    for (int index = 0; index < 500; index++)
      jdbc.update(
        """
          INSERT INTO vault_items (id,user_id,label,url,username,policy_id,aad_version,envelope_bytes,expires_at,last_rotated_at,notify_before_days,created_at,updated_at)
          SELECT ?,user_id,label,url,username,policy_id,aad_version,envelope_bytes,expires_at,last_rotated_at,notify_before_days,created_at,updated_at FROM vault_items WHERE id=?
          """,
        UUID.randomUUID(), first);
    assertThat(code(() -> exports.previewBrowser(browser, all))).isEqualTo(EXPORT_LIMIT_EXCEEDED);
    verify(vault, never()).openPassword(any());
    verify(backups, never()).encrypt(any(), any());
  }

  @Test
  void wrongCurrentProofAndWrongNamespaceCannotOpenOrDeliverFiles() {
    String marker = exports.previewBrowser(browser, all).snapshot();
    assertThat(code(() -> exports.downloadBrowser(browser, all, marker, UUID.randomUUID().toString().toCharArray(),
      backupPhrase.toCharArray(), bytes -> {
        throw new AssertionError();
      }))).isEqualTo(EXPORT_REAUTH_FAILED);
    var bearerSnapshot = resolver.resolve(SessionTokenDigest.digest(bearer.token()), SessionTransport.BEARER)
      .orElseThrow();
    for (AuthenticatedSession acting : new AuthenticatedSession[]{null, bearerSnapshot,
      ExportSessionFixture.snapshot(UUID.randomUUID(), browser.digest(), browser.expiresAt(),
        SessionTransport.BROWSER_COOKIE),
      ExportSessionFixture.snapshot(browser.ownerId(), browser.digest(), clock.instant(),
        SessionTransport.BROWSER_COOKIE)}) {
      assertThat(code(() -> exports.previewBrowser(acting, all))).isEqualTo(EXPORT_SESSION_REQUIRED);
      char[] account = accountPassword.toCharArray(), phrase = backupPhrase.toCharArray();
      assertThat(code(() -> exports.downloadBrowser(acting, all, marker, account, phrase, bytes -> {
        throw new AssertionError();
      }))).isEqualTo(EXPORT_SESSION_REQUIRED);
      assertThat(cleared(account) && cleared(phrase)).isTrue();
    }
    verify(vault, never()).openPassword(any());
    verify(backups, never()).encrypt(any(), any());
  }

  @Test
  void freshProofRefusesRevocationPasswordReplacementExpiryAndNamespaceChangesBeforePreparation() throws Exception {
    for (int writer = 0; writer < 4; writer++) {
      var ready = new CountDownLatch(1);
      var release = new CountDownLatch(1);
      doAnswer(call -> {
        Object result = call.callRealMethod();
        ready.countDown();
        await(release);
        return result;
      }).when(passwords).verifyAndClear(any(), any(), any());
      String marker = exports.previewBrowser(browser, all).snapshot();
      try (var pool = Executors.newSingleThreadExecutor()) {
        var pending = pool.submit(() -> code(() -> exports.downloadBrowser(browser, all, marker,
          accountPassword.toCharArray(), backupPhrase.toCharArray(), bytes -> {
            throw new AssertionError();
          })));
        try {
          await(ready);
          mutate(writer);
        } finally {
          release.countDown();
        }
        assertThat(pending.get(15, TimeUnit.SECONDS)).isEqualTo(EXPORT_SESSION_REQUIRED);
      } finally {
        release.countDown();
      }
      verify(vault, never()).openPassword(any());
      reset(passwords);
      isolatedState();
    }
    verify(vault, never()).openPassword(any());
  }

  @Test
  void revocationAfterPayloadPreparationStopsEncryptionAndClearsPreparedPlaintext() {
    var prepared = new AtomicReference<ObjectNode>();
    doAnswer(call -> {
      java.util.function.Consumer<ObjectNode> realCustody = call.getArgument(3);
      call.getArguments()[3] = (java.util.function.Consumer<ObjectNode>) node -> {
        prepared.set(node);
        realCustody.accept(node);
      };
      Object result = call.callRealMethod();
      independentWriter(() -> mutate(0));
      return result;
    }).when(snapshots).prepareForExport(any(), any(), anyString(), any());
    String marker = exports.previewBrowser(browser, all).snapshot();
    assertThat(code(() -> exports.downloadBrowser(browser, all, marker, accountPassword.toCharArray(),
      backupPhrase.toCharArray(), bytes -> {
        throw new AssertionError();
      }))).isEqualTo(EXPORT_SESSION_REQUIRED);
    assertThat(prepared.get() != null && prepared.get().isEmpty()).isTrue();
    verify(backups, never()).encrypt(any(), any());
  }

  @Test
  void revocationAfterEncryptionStopsOutputAndClearsContainerAndInputs() {
    var produced = new AtomicReference<byte[]>();
    doAnswer(call -> {
      Object result = call.callRealMethod();
      produced.set((byte[]) result);
      independentWriter(() -> mutate(0));
      return result;
    }).when(backups).encrypt(any(), any());
    char[] account = accountPassword.toCharArray(), phrase = backupPhrase.toCharArray();
    String marker = exports.previewBrowser(browser, all).snapshot();
    assertThat(code(() -> exports.downloadBrowser(browser, all, marker, account, phrase, bytes -> {
      throw new AssertionError();
    }))).isEqualTo(EXPORT_SESSION_REQUIRED);
    assertThat(cleared(account) && cleared(phrase) && produced.get() != null && cleared(produced.get())).isTrue();
  }

  @Test
  void legacyShortProofAndEqualValuedDistinctPasswordsKeepTheirExistingContracts() throws Exception {
    accountPassword = "old";
    jdbc.update("UPDATE users SET password_hash=?,email_verified_at=NULL,legacy_access_granted=TRUE WHERE id=?",
      passwords.hash(dev.keynest.manager.security.PasswordHashingService.Work.startup(), accountPassword),
      browser.ownerId());
    String marker = exports.previewBrowser(browser, all).snapshot();
    byte[] file = download(browser, all, marker, accountPassword, backupPhrase);
    Arrays.fill(file, (byte) 0);
    accountPassword = UUID.randomUUID() + "Aa1!";
    jdbc.update("UPDATE users SET password_hash=? WHERE id=?",
      passwords.hash(dev.keynest.manager.security.PasswordHashingService.Work.startup(), accountPassword),
      browser.ownerId());
    file = download(browser, all, marker, accountPassword, accountPassword);
    JsonNode opened = null;
    try {
      opened = new EncryptedVaultBackup().decrypt(file, accountPassword.toCharArray());
      assertThat(opened.path("items").size()).isEqualTo(2);
    } finally {
      Arrays.fill(file, (byte) 0);
      if (opened instanceof ObjectNode node)
        node.removeAll();
    }
  }

  @Test
  void proofAndEncryptionRunOutsideTransactionsWhileSourcePreparationUsesRepeatableRead() throws Exception {
    doAnswer(call -> {
      assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
      return call.callRealMethod();
    }).when(passwords).verifyAndClear(any(), any(), any());
    doAnswer(call -> {
      assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
      return call.callRealMethod();
    }).when(backups).encrypt(any(), any());
    doAnswer(call -> {
      assertThat(TransactionSynchronizationManager.isActualTransactionActive()
        && TransactionSynchronizationManager.isCurrentTransactionReadOnly()).isTrue();
      return call.callRealMethod();
    }).when(snapshots).prepareForExport(any(), any(), anyString(), any());
    byte[] file = download(browser, all, exports.previewBrowser(browser, all).snapshot(), accountPassword,
      backupPhrase);
    Arrays.fill(file, (byte) 0);
    var ambient = committed();
    char[] account = accountPassword.toCharArray(), phrase = backupPhrase.toCharArray();
    ambient.executeWithoutResult(tx -> {
      assertThat(code(() -> exports.previewBrowser(browser, all))).isEqualTo(EXPORT_DATA_UNAVAILABLE);
      assertThat(code(() -> exports.downloadBrowser(browser, all, "0".repeat(64), account, phrase, bytes -> {
        throw new AssertionError();
      }))).isEqualTo(EXPORT_DATA_UNAVAILABLE);
    });
    assertThat(cleared(account) && cleared(phrase)).isTrue();
  }

  @Test
  void currentVersionReadsDoNotTrustOldJpaStateOrARepeatableReadPool() {
    String marker = exports.previewBrowser(browser, all).snapshot();
    jdbc.update("UPDATE auth_sessions SET transport_kind='BEARER' WHERE token_digest=?", browser.digest());
    assertThat(code(() -> exports.previewBrowser(browser, all))).isEqualTo(EXPORT_SESSION_REQUIRED);
    assertThat(code(() -> exports.downloadBrowser(browser, all, marker, accountPassword.toCharArray(),
      backupPhrase.toCharArray(), bytes -> {
        throw new AssertionError();
      }))).isEqualTo(EXPORT_SESSION_REQUIRED);
  }

  @Test
  void typedAndBearerFlowsShareCapacityThroughSuccessfulAndFailedOutput() throws Exception {
    for (boolean typed : new boolean[]{true, false}) {
      String marker = exports.previewBrowser(browser, all).snapshot();
      var ready = new CountDownLatch(1);
      var release = new CountDownLatch(1);
      var borrowed = new AtomicReference<byte[]>();
      try (var pool = Executors.newSingleThreadExecutor()) {
        var active = pool.submit(() -> {
          try {
            VaultExportService.Output output = bytes -> {
              borrowed.set(bytes);
              ready.countDown();
              await(release);
              throw new IOException(UUID.randomUUID().toString());
            };
            if (typed)
              exports.downloadBrowser(browser, all, marker, accountPassword.toCharArray(), backupPhrase.toCharArray(),
                output);
            else
              exports.downloadBearer(bearer.token(), users.findById(bearer.userId()).orElseThrow(), all, marker,
                accountPassword.toCharArray(), backupPhrase.toCharArray(), output);
          } catch (IOException expected) {
            return true;
          }
          return false;
        });
        try {
          await(ready);
          char[] account = accountPassword.toCharArray(), phrase = backupPhrase.toCharArray();
          assertThat(code(() -> {
            if (typed)
              exports.downloadBearer(bearer.token(), users.findById(bearer.userId()).orElseThrow(), all, marker,
                account, phrase, bytes -> {
                });
            else
              exports.downloadBrowser(browser, all, marker, account, phrase, bytes -> {
              });
          })).isEqualTo(EXPORT_BUSY);
          assertThat(cleared(account) && cleared(phrase)).isTrue();
        } finally {
          release.countDown();
        }
        assertThat(active.get(15, TimeUnit.SECONDS)).isTrue();
      } finally {
        release.countDown();
      }
      assertThat(borrowed.get() != null && cleared(borrowed.get())).isTrue();
      try (var lease = admission.acquire()) {
        assertThat(lease != null).isTrue();
      }
    }
  }

  @Test
  void existingGlobalPasswordBudgetRefusesTypedExportWithoutOpeningSecrets() throws Exception {
    var ready = new CountDownLatch(4);
    var release = new CountDownLatch(1);
    doAnswer(call -> {
      ready.countDown();
      await(release);
      return false;
    }).when(hasher).verifyPassword(any(), any());
    try (var pool = Executors.newFixedThreadPool(4)) {
      var active = new java.util.ArrayList<java.util.concurrent.Future<Boolean>>();
      for (int index = 0; index < 4; index++)
        active
          .add(pool.submit(() -> passwords.verify(dev.keynest.manager.security.PasswordHashingService.Work.startup(),
            UUID.randomUUID().toString(), "synthetic")));
      try {
        await(ready);
        String marker = exports.previewBrowser(browser, all).snapshot();
        char[] account = accountPassword.toCharArray(), phrase = backupPhrase.toCharArray();
        assertThat(code(() -> exports.downloadBrowser(browser, all, marker, account, phrase, bytes -> {
          throw new AssertionError();
        }))).isEqualTo(EXPORT_BUSY);
        assertThat(cleared(account) && cleared(phrase)).isTrue();
        verify(vault, never()).openPassword(any());
      } finally {
        release.countDown();
      }
      for (var worker : active)
        assertThat(worker.get(15, TimeUnit.SECONDS)).isFalse();
    } finally {
      release.countDown();
    }
  }

  UUID add(UserAccount owner, String label, String username) {
    return vault.create(owner, new VaultService.CreateVaultItemRequest(label, "https://example.invalid/login", username,
      null, true, null, 30, 14)).id();
  }
  byte[] download(AuthenticatedSession acting, VaultExportSelection selection, String snapshot, String password,
    String passphrase) throws IOException {
    var copy = new AtomicReference<byte[]>();
    var borrowed = new AtomicReference<byte[]>();
    char[] account = password.toCharArray(), phrase = passphrase.toCharArray();
    exports.downloadBrowser(acting, selection, snapshot, account, phrase, bytes -> {
      copy.set(bytes.clone());
      borrowed.set(bytes);
    });
    assertThat(cleared(account) && cleared(phrase) && borrowed.get() != null && cleared(borrowed.get())).isTrue();
    return copy.get();
  }
  TransactionTemplate committed() {
    var tx = new TransactionTemplate(manager);
    tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    return tx;
  }
  void mutate(int kind) {
    if (kind == 0)
      committed().executeWithoutResult(tx -> {
        var owner = users.findForPolicyUpdate(browser.ownerId()).orElseThrow();
        revocations.revoke(owner.getId(), owner.getPasswordHash(), SessionTokenDigest.digest(bearer.token()));
      });
    else if (kind == 1)
      committed().executeWithoutResult(tx -> {
        var owner = users.findForPolicyUpdate(browser.ownerId()).orElseThrow();
        replacements.replace(owner.getId(), owner.getPasswordHash(), SessionTokenDigest.digest(bearer.token()),
          passwords.hash(dev.keynest.manager.security.PasswordHashingService.Work.startup(),
            UUID.randomUUID().toString()));
      });
    else
      committed().executeWithoutResult(tx -> {
        users.findForPolicyUpdate(browser.ownerId()).orElseThrow();
        if (kind == 2)
          jdbc.update("UPDATE auth_sessions SET expires_at=? WHERE token_digest=?",
            clock.instant().minusSeconds(1).atOffset(ZoneOffset.UTC), browser.digest());
        else
          jdbc.update("UPDATE auth_sessions SET transport_kind='BEARER' WHERE token_digest=?", browser.digest());
      });
  }
  void independentWriter(Runnable writer) {
    try (var worker = Executors.newSingleThreadExecutor()) {
      worker.submit(writer).get(10, TimeUnit.SECONDS);
    } catch (Exception failure) {
      throw new IllegalStateException("Independent writer failed");
    }
  }
  @FunctionalInterface
  interface Work {
    void run() throws IOException;
  }
  static VaultExportFailure.Code code(Work operation) {
    try {
      operation.run();
      return null;
    } catch (VaultExportFailure failure) {
      return failure.code();
    } catch (IOException unexpected) {
      throw new IllegalStateException("Unexpected output failure");
    }
  }
  static boolean cleared(char[] value) {
    return Arrays.equals(value, new char[value.length]);
  }
  static boolean cleared(byte[] value) {
    return Arrays.equals(value, new byte[value.length]);
  }
  static void await(CountDownLatch latch) {
    try {
      if (!latch.await(10, TimeUnit.SECONDS))
        throw new IllegalStateException("Coordination timed out");
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Coordination interrupted");
    }
  }
}
