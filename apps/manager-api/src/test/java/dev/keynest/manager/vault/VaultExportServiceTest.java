package dev.keynest.manager.vault;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static dev.keynest.manager.vault.VaultExportFailure.Code.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.keynest.manager.auth.*;
import dev.keynest.manager.security.PasswordHashingService;
import dev.keynest.manager.vault.export.EncryptedVaultBackup;
import java.io.IOException;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.server.ResponseStatusException;

class VaultExportServiceTest {
  private final AuthService auth = mock(AuthService.class);
  private final PasswordHashingService passwords = mock(PasswordHashingService.class);
  private final OwnerSessionProof proof = mock(OwnerSessionProof.class);
  private final VaultExportSnapshots snapshots = mock(VaultExportSnapshots.class);
  private final EncryptedVaultBackup backups = mock(EncryptedVaultBackup.class);
  private final VaultExportAdmission admission = new VaultExportAdmission();
  private final VaultExportService service = new VaultExportService(auth, passwords, proof, snapshots, admission,
    backups);
  private final UserAccount owner = dev.keynest.manager.testing.TestAccounts.account(UUID.randomUUID(),
    "synthetic@example.invalid", "stored-hash", Instant.now());
  private final AuthenticatedSession browser = ExportSessionFixture.snapshot(owner.getId(),
    SessionTokenDigest.digest(UUID.randomUUID().toString()), Instant.now().plusSeconds(600),
    SessionTransport.BROWSER_COOKIE);
  private final VaultExportSelection selection = new VaultExportSelection(VaultExportSelection.Scope.ALL, List.of());
  private final String snapshot = "a".repeat(64);
  private final ObjectNode payload = new ObjectMapper().createObjectNode().put("private", UUID.randomUUID().toString());
  private final byte[] file = new byte[]{9, 8, 7};

  private void ready() {
    when(auth.requireUser(anyString())).thenReturn(owner);
    when(passwords.verifyAndClear(any(), any(), anyString())).thenReturn(true);
    when(proof.verify(any(), any(), any())).thenReturn("stored-hash");
    when(proof.readCurrentHash(any())).thenReturn("stored-hash");
    when(snapshots.preview(any(UUID.class), any()))
      .thenReturn(new VaultExportSnapshots.Preview("keynest", true, 1, 1, snapshot, Instant.now(), 0, false));
    doAnswer(call -> {
      Consumer<ObjectNode> custody = call.getArgument(3);
      custody.accept(payload);
      return null;
    }).when(snapshots).prepareForExport(any(), any(), anyString(), any());
    when(backups.encrypt(any(), any())).thenReturn(file);
  }

  @Test
  void bearerExportReauthenticationIsOwnerPasswordWork() throws Exception {
    ready();
    service.downloadBearer("Bearer synthetic", owner, selection, snapshot, privateInput(), privateInput(), bytes -> {
    });
    var work = org.mockito.ArgumentCaptor.forClass(PasswordHashingService.Work.class);
    verify(passwords).verifyAndClear(work.capture(), any(), anyString());
    assertThat(work.getValue().kind()).isEqualTo(PasswordHashingService.Kind.OWNER);
    assertThat(work.getValue().ownerId()).isEqualTo(owner.getId());
  }

  @Test
  void synchronousOutputFailureClearsBorrowedBytesPlaintextAndCredentialsBeforeReleasingCapacity() throws Exception {
    ready();
    char[] account = privateInput(), phrase = privateInput();
    boolean fixed = false;
    try {
      service.downloadBrowser(browser, selection, snapshot, account, phrase, bytes -> {
        assertThat(bytes == file && !cleared(bytes)).isTrue();
        assertThat(code(admission::acquire)).isEqualTo(EXPORT_BUSY);
        throw new IOException(UUID.randomUUID().toString());
      });
    } catch (IOException failure) {
      fixed = "Export output unavailable".equals(failure.getMessage()) && failure.getCause() == null;
    }
    assertThat(fixed && cleared(file) && payload.isEmpty() && cleared(account) && cleared(phrase)).isTrue();
    try (var released = admission.acquire()) {
      assertThat(released != null).isTrue();
    }
  }

  @Test
  void lateReadCompletionFailureClearsPayloadEvenWhenTheSnapshotCallNeverReturnsIt() {
    ready();
    doAnswer(call -> {
      Consumer<ObjectNode> custody = call.getArgument(3);
      custody.accept(payload);
      throw new IllegalStateException(UUID.randomUUID().toString());
    }).when(snapshots).prepareForExport(any(), any(), anyString(), any());
    char[] account = privateInput(), phrase = privateInput();
    assertThat(code(() -> service.downloadBrowser(browser, selection, snapshot, account, phrase, bytes -> {
      throw new AssertionError();
    }))).isEqualTo(EXPORT_DATA_UNAVAILABLE);
    assertThat(cleared(account) && cleared(phrase) && payload.isEmpty()).isTrue();
    verify(backups, never()).encrypt(any(), any());
    try (var released = admission.acquire()) {
      assertThat(released != null).isTrue();
    }
  }

  @Test
  void credentialChangesAfterPreparationAndEncryptionNeverReachOutput() {
    for (boolean afterEncryption : new boolean[]{false, true}) {
      ready();
      payload.put("private", UUID.randomUUID().toString());
      Arrays.fill(file, (byte) 9);
      if (afterEncryption)
        doReturn("stored-hash", "stored-hash", "changed-hash").when(proof).readCurrentHash(any());
      else
        doReturn("stored-hash", "changed-hash").when(proof).readCurrentHash(any());
      char[] account = privateInput(), phrase = privateInput();
      assertThat(code(() -> service.downloadBrowser(browser, selection, snapshot, account, phrase, bytes -> {
        throw new AssertionError();
      }))).isEqualTo(EXPORT_REAUTH_FAILED);
      assertThat(cleared(account) && cleared(phrase) && payload.isEmpty()).isTrue();
      if (afterEncryption)
        assertThat(cleared(file)).isTrue();
    }
  }

  @Test
  void namespaceInputAliasAndAmbientRefusalDoNotPerformPasswordOrPayloadWork() {
    ready();
    var bearer = ExportSessionFixture.snapshot(browser.ownerId(), browser.digest(), browser.expiresAt(),
      SessionTransport.BEARER);
    char[] account = privateInput(), phrase = privateInput();
    assertThat(code(() -> service.downloadBrowser(bearer, selection, snapshot, account, phrase, bytes -> {
    }))).isEqualTo(EXPORT_SESSION_REQUIRED);
    assertThat(cleared(account) && cleared(phrase)).isTrue();
    for (char[] invalid : new char[][]{null, new char[0], new char[1025], " ".repeat(15).toCharArray(),
      ("x".repeat(15) + "\uD800").toCharArray()}) {
      char[] current = privateInput();
      assertThat(code(() -> service.downloadBrowser(browser, selection, snapshot, current, invalid, bytes -> {
      }))).isEqualTo(EXPORT_INVALID_REQUEST);
      assertThat(cleared(current) && (invalid == null || cleared(invalid))).isTrue();
    }
    char[] alias = privateInput();
    assertThat(code(() -> service.downloadBrowser(browser, selection, snapshot, alias, alias, bytes -> {
    }))).isEqualTo(EXPORT_INVALID_REQUEST);
    assertThat(cleared(alias)).isTrue();
    char[] current = privateInput(), backup = privateInput();
    try {
      TransactionSynchronizationManager.setActualTransactionActive(true);
      assertThat(code(() -> service.downloadBrowser(browser, selection, snapshot, current, backup, bytes -> {
      }))).isEqualTo(EXPORT_DATA_UNAVAILABLE);
    } finally {
      TransactionSynchronizationManager.setActualTransactionActive(false);
    }
    assertThat(cleared(current) && cleared(backup)).isTrue();
    verify(proof, never()).verify(any(), any(), any());
    verifyNoInteractions(backups);
  }

  @Test
  void bothTransportsShareTheSameLeaseThroughOutputAndCleanupInBothDirections() throws Exception {
    for (boolean browserFirst : new boolean[]{false, true}) {
      ready();
      payload.put("private", UUID.randomUUID().toString());
      Arrays.fill(file, (byte) 9);
      var entered = new CountDownLatch(1);
      var release = new CountDownLatch(1);
      try (var pool = Executors.newSingleThreadExecutor()) {
        var first = pool.submit(() -> {
          try {
            download(browserFirst, privateInput(), privateInput(), bytes -> {
              entered.countDown();
              await(release);
            });
          } catch (IOException impossible) {
            throw new IllegalStateException("Unexpected output failure");
          }
        });
        try {
          await(entered);
          char[] account = privateInput(), phrase = privateInput();
          assertThat(code(() -> download(!browserFirst, account, phrase, bytes -> {
          }))).isEqualTo(EXPORT_BUSY);
          assertThat(cleared(account) && cleared(phrase)).isTrue();
          assertThat(code(() -> {
            if (browserFirst)
              service.previewBearer("Bearer synthetic", owner, selection);
            else
              service.previewBrowser(browser, selection);
          })).isEqualTo(EXPORT_BUSY);
        } finally {
          release.countDown();
        }
        first.get(10, TimeUnit.SECONDS);
      } finally {
        release.countDown();
      }
      assertThat(cleared(file) && payload.isEmpty()).isTrue();
    }
  }

  @Test
  void typedFailuresAreFixedAndDoNotRetainPrivateCauses() {
    ready();
    for (HttpStatus status : new HttpStatus[]{HttpStatus.UNAUTHORIZED, HttpStatus.FORBIDDEN,
      HttpStatus.SERVICE_UNAVAILABLE}) {
      doThrow(new ResponseStatusException(status, UUID.randomUUID().toString())).when(proof).verify(any(), any(),
        any());
      char[] account = privateInput(), phrase = privateInput();
      var result = code(() -> service.downloadBrowser(browser, selection, snapshot, account, phrase, bytes -> {
      }));
      assertThat(result == (status == HttpStatus.UNAUTHORIZED
        ? EXPORT_SESSION_REQUIRED
        : status == HttpStatus.FORBIDDEN ? EXPORT_REAUTH_FAILED : EXPORT_BUSY)).isTrue();
      assertThat(cleared(account) && cleared(phrase)).isTrue();
    }
    doThrow(new IllegalStateException(UUID.randomUUID().toString())).when(proof).verify(any(), any(), any());
    assertThat(
      code(() -> service.downloadBrowser(browser, selection, snapshot, privateInput(), privateInput(), bytes -> {
      }))).isEqualTo(EXPORT_DATA_UNAVAILABLE);
    verifyNoInteractions(backups);
  }

  private void download(boolean typed, char[] current, char[] phrase, VaultExportService.Output output)
    throws IOException {
    if (typed)
      service.downloadBrowser(browser, selection, snapshot, current, phrase, output);
    else
      service.downloadBearer("Bearer synthetic", owner, selection, snapshot, current, phrase, output);
  }
  private static char[] privateInput() {
    return UUID.randomUUID().toString().toCharArray();
  }
  private static boolean cleared(char[] value) {
    return Arrays.equals(value, new char[value.length]);
  }
  private static boolean cleared(byte[] value) {
    return Arrays.equals(value, new byte[value.length]);
  }
  @FunctionalInterface
  interface Work {
    void run() throws IOException;
  }
  private static VaultExportFailure.Code code(Work action) {
    try {
      action.run();
      return null;
    } catch (VaultExportFailure failure) {
      assertThat(failure.getCause() == null && failure.getMessage().equals(failure.code().name())).isTrue();
      return failure.code();
    } catch (IOException unexpected) {
      throw new IllegalStateException("Unexpected output failure");
    }
  }
  private static void await(CountDownLatch latch) {
    try {
      if (!latch.await(10, TimeUnit.SECONDS))
        throw new IllegalStateException("Coordination timed out");
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Coordination interrupted");
    }
  }
}
