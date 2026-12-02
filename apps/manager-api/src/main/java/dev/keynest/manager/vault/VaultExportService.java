package dev.keynest.manager.vault;

import static dev.keynest.manager.vault.VaultExportFailure.Code.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.keynest.manager.auth.AuthService;
import dev.keynest.manager.auth.AuthenticatedSession;
import dev.keynest.manager.auth.OwnerSessionProof;
import dev.keynest.manager.auth.SessionTransport;
import dev.keynest.manager.auth.UserAccount;
import dev.keynest.manager.security.PasswordHashingService;
import dev.keynest.manager.vault.export.EncryptedVaultBackup;
import java.io.IOException;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicReference;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.server.ResponseStatusException;

/** Synchronous native export. Trusted HTTP callers admit credentials/Origin/CSRF and parse bounded input first. */
@Service
public final class VaultExportService {
  private final AuthService auth;
  private final PasswordHashingService passwords;
  private final OwnerSessionProof proof;
  private final VaultExportSnapshots snapshots;
  private final VaultExportAdmission admission;
  private final EncryptedVaultBackup backups;

  public VaultExportService(AuthService auth, PasswordHashingService passwords, OwnerSessionProof proof,
    VaultExportSnapshots snapshots, VaultExportAdmission admission, EncryptedVaultBackup backups) {
    this.auth = auth;
    this.passwords = passwords;
    this.proof = proof;
    this.snapshots = snapshots;
    this.admission = admission;
    this.backups = backups;
  }

  /** The bearer controller independently authenticated this server-loaded owner before bounded parsing. */
  public VaultExportSnapshots.Preview previewBearer(String authorization, UserAccount initial,
    VaultExportSelection selection) {
    return preview(initial.getId(), selection, () -> currentBearer(authorization, initial, initial.getPasswordHash()));
  }

  /** Internal cookie path only; a stored snapshot alone is not continuing authority. */
  public VaultExportSnapshots.Preview previewBrowser(AuthenticatedSession acting, VaultExportSelection selection) {
    try {
      independent();
      browser(acting);
      String version = proof.readCurrentHash(acting);
      return preview(acting.ownerId(), selection, () -> currentBrowser(acting, version));
    } catch (VaultExportFailure fixed) {
      throw fixed;
    } catch (ResponseStatusException fixed) {
      throw mapped(fixed);
    } catch (RuntimeException failure) {
      throw new VaultExportFailure(EXPORT_DATA_UNAVAILABLE);
    }
  }

  private VaultExportSnapshots.Preview preview(UUID owner, VaultExportSelection selection, Runnable current) {
    try {
      independent();
      if (selection == null)
        throw new VaultExportFailure(EXPORT_INVALID_REQUEST);
      try (var work = admission.acquire()) {
        var result = snapshots.preview(owner, selection);
        current.run();
        return result;
      }
    } catch (VaultExportFailure fixed) {
      throw fixed;
    } catch (ResponseStatusException fixed) {
      throw mapped(fixed);
    } catch (RuntimeException failure) {
      throw new VaultExportFailure(EXPORT_DATA_UNAVAILABLE);
    }
  }

  public void downloadBearer(String authorization, UserAccount initial, VaultExportSelection selection, String snapshot,
    char[] accountPassword, char[] backupPassphrase, Output output) throws IOException {
    download(selection, snapshot, accountPassword, backupPassphrase, output, () -> {
      if (!passwords.verifyAndClear(PasswordHashingService.Work.owner(initial.getId()), accountPassword,
        initial.getPasswordHash()))
        throw new VaultExportFailure(EXPORT_REAUTH_FAILED);
      return initial.getPasswordHash();
    }, hash -> {
      currentBearer(authorization, initial, hash);
      return initial.getId();
    });
  }

  public void downloadBrowser(AuthenticatedSession acting, VaultExportSelection selection, String snapshot,
    char[] accountPassword, char[] backupPassphrase, Output output) throws IOException {
    download(selection, snapshot, accountPassword, backupPassphrase, output, () -> {
      browser(acting);
      return proof.verify(acting, accountPassword, hash -> hash);
    }, hash -> {
      currentBrowser(acting, hash);
      return acting.ownerId();
    });
  }

  private void download(VaultExportSelection selection, String snapshot, char[] accountPassword,
    char[] backupPassphrase, Output output, Supplier<String> verify, Function<String, UUID> current)
    throws IOException {
    try {
      independent();
      credentials(selection, snapshot, accountPassword, backupPassphrase, output);
      try (var work = admission.acquire()) {
        byte[] file = null;
        var prepared = new AtomicReference<ObjectNode>();
        try {
          String hash = verify.get();
          UUID owner = current.apply(hash);
          snapshots.prepareForExport(owner, selection, snapshot, prepared::set);
          ObjectNode payload = prepared.get();
          if (payload == null)
            throw new VaultExportFailure(EXPORT_DATA_UNAVAILABLE);
          // A revoked session must not progress from plaintext preparation into container encryption.
          current.apply(hash);
          try {
            file = backups.encrypt(payload, backupPassphrase);
          } catch (IllegalStateException busy) {
            throw new VaultExportFailure(EXPORT_BUSY);
          } catch (IllegalArgumentException invalid) {
            throw new VaultExportFailure(EXPORT_DATA_UNAVAILABLE);
          }
          payload.removeAll();
          prepared.set(null);
          current.apply(hash);
          output.write(file);
        } finally {
          if (prepared.get() != null)
            prepared.get().removeAll();
          if (file != null)
            Arrays.fill(file, (byte) 0);
          clear(accountPassword);
          clear(backupPassphrase);
        }
      }
    } catch (VaultExportFailure fixed) {
      throw fixed;
    } catch (ResponseStatusException fixed) {
      throw mapped(fixed);
    } catch (IOException failure) {
      throw new IOException("Export output unavailable");
    } catch (RuntimeException failure) {
      throw new VaultExportFailure(EXPORT_DATA_UNAVAILABLE);
    } finally {
      clear(accountPassword);
      clear(backupPassphrase);
    }
  }

  private void currentBearer(String authorization, UserAccount initial, String hash) {
    UserAccount current = auth.requireUser(authorization);
    if (!current.getId().equals(initial.getId()))
      throw new VaultExportFailure(EXPORT_SESSION_REQUIRED);
    if (!current.getPasswordHash().equals(hash))
      throw new VaultExportFailure(EXPORT_REAUTH_FAILED);
  }
  private void currentBrowser(AuthenticatedSession acting, String hash) {
    browser(acting);
    if (!proof.readCurrentHash(acting).equals(hash))
      throw new VaultExportFailure(EXPORT_REAUTH_FAILED);
  }
  private static void browser(AuthenticatedSession acting) {
    if (acting == null || acting.transport() != SessionTransport.BROWSER_COOKIE)
      throw new VaultExportFailure(EXPORT_SESSION_REQUIRED);
  }
  private static void independent() {
    if (TransactionSynchronizationManager.isActualTransactionActive())
      throw new VaultExportFailure(EXPORT_DATA_UNAVAILABLE);
  }
  private static void credentials(VaultExportSelection selection, String snapshot, char[] account, char[] phrase,
    Output output) {
    if (selection == null || snapshot == null || !snapshot.matches("[0-9a-f]{64}") || output == null || account == null
      || account.length == 0 || account.length > 32768 || account == phrase || phrase == null || phrase.length > 1024
      || Character.codePointCount(phrase, 0, phrase.length) < 15)
      throw new VaultExportFailure(EXPORT_INVALID_REQUEST);
    boolean nonblank = false;
    for (int index = 0; index < phrase.length; index++) {
      char value = phrase[index];
      nonblank |= !Character.isWhitespace(value);
      if (Character.isHighSurrogate(value)) {
        if (++index >= phrase.length || !Character.isLowSurrogate(phrase[index]))
          throw new VaultExportFailure(EXPORT_INVALID_REQUEST);
      } else if (Character.isLowSurrogate(value))
        throw new VaultExportFailure(EXPORT_INVALID_REQUEST);
    }
    if (!nonblank)
      throw new VaultExportFailure(EXPORT_INVALID_REQUEST);
  }
  private static VaultExportFailure mapped(ResponseStatusException failure) {
    return new VaultExportFailure(switch (failure.getStatusCode().value()) {
      case 401 -> EXPORT_SESSION_REQUIRED;
      case 403 -> EXPORT_REAUTH_FAILED;
      case 400 -> EXPORT_INVALID_REQUEST;
      case 429, 503 -> EXPORT_BUSY;
      default -> EXPORT_DATA_UNAVAILABLE;
    });
  }
  private static void clear(char[] value) {
    if (value != null)
      Arrays.fill(value, '\0');
  }

  /** Borrowed encrypted bytes for one synchronous write; never retain, log or return them from the callback. */
  @FunctionalInterface
  public interface Output {
    void write(byte[] encrypted) throws IOException;
  }
}
