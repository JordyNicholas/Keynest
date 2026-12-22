package dev.keynest.manager.vault;

import dev.keynest.policy.kind.CredentialKind;
import dev.keynest.policy.kind.CredentialKinds;
import dev.keynest.policy.rules.PasswordRulesParser;
import dev.keynest.manager.policy.ItemRulesText;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.keynest.manager.auth.UserAccountRepository;
import dev.keynest.manager.vault.export.EncryptedVaultBackup;
import jakarta.persistence.EntityManager;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.UUID;
import java.util.List;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import static dev.keynest.manager.vault.VaultRestoreFailure.Code.*;

/**
 * Restore core. The trusted overload is internal; HTTP supplies a transactional authorization guard.
 * No agent capability is registered.
 */
@Service
public class VaultRestoreService {
  private final UserAccountRepository users;
  private final EntityManager em;
  private final VaultService vault;
  private final EncryptedVaultBackup backups;
  private final VaultExportAdmission admission;
  private final TransactionTemplate transaction;
  private final Clock clock;
  private final VaultRestoreComparison comparison;

  public VaultRestoreService(UserAccountRepository users, EntityManager em, VaultService vault,
    EncryptedVaultBackup backups, VaultExportAdmission admission, PlatformTransactionManager transactions, Clock clock,
    VaultRestoreComparison comparison) {
    this.users = users;
    this.em = em;
    this.vault = vault;
    this.backups = backups;
    this.admission = admission;
    this.clock = clock;
    transaction = new TransactionTemplate(transactions);
    // Commit/rollback completes inside the work lease, independent of any caller transaction.
    transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    transaction.setTimeout(30);
    this.comparison = comparison;
  }

  public Preview preview(UUID receiver, byte[] file, char[] passphrase) {
    return preview(receiver, file, passphrase, null);
  }

  public Preview preview(UUID receiver, byte[] file, char[] passphrase, List<VaultRestoreDecision> decisions) {
    try (var work = acquire(); var decoded = open(receiver, file, passphrase, null)) {
      return transaction.execute(status -> {
        lock(receiver);
        try {
          decoded.payload.path("items").forEach(VaultRestoreService::requireKind);
          var state = comparison.inspect(receiver, decoded.payload.path("items"));
          var selection = state.select(decisions);
          return new Preview(decoded.payload.path("items").size(), selection.newItemCount(),
            selection.updatedItemCount(), selection.skippedCount(), state.entries(), selection.decisions(),
            snapshot(receiver, decoded.file) + "." + state.snapshot(), clock.instant(), true);
        } catch (VaultRestoreFailure expected) {
          throw expected;
        } catch (Exception ignored) {
          throw new VaultRestoreFailure(RESTORE_FAILED);
        }
      });
    } catch (VaultRestoreFailure expected) {
      throw expected;
    } catch (Exception ignored) {
      throw new VaultRestoreFailure(RESTORE_FAILED);
    } finally {
      wipe(passphrase);
    }
  }

  /** The consistency marker binds the file and receiving state; it is not an approval token. */
  public Result restore(UUID receiver, byte[] file, char[] passphrase, String reviewedSnapshot) {
    return restore(receiver, file, passphrase, reviewedSnapshot, () -> {
    });
  }

  /** Runs the transport guard inside the receiving transaction before writing and before commit. */
  public Result restore(UUID receiver, byte[] file, char[] passphrase, String reviewedSnapshot,
    Runnable authorizationCheck) {
    return restore(receiver, file, passphrase, reviewedSnapshot, null, authorizationCheck);
  }

  public Result restore(UUID receiver, byte[] file, char[] passphrase, String reviewedSnapshot,
    List<VaultRestoreDecision> decisions, Runnable authorizationCheck) {
    try (var work = acquire()) {
      if (reviewedSnapshot == null || !reviewedSnapshot.matches("[0-9a-f]{64}\\.[0-9a-f]{64}"))
        throw new VaultRestoreFailure(RESTORE_CHANGED);
      String[] reviewed = reviewedSnapshot.split("\\.");
      try (var decoded = open(receiver, file, passphrase, reviewed[0])) {
        return transaction.execute(status -> {
          lock(receiver);
          authorizationCheck.run();
          VaultRestoreComparison.State state;
          try {
            decoded.payload.path("items").forEach(VaultRestoreService::requireKind);
            state = comparison.inspect(receiver, decoded.payload.path("items"));
          } catch (VaultRestoreFailure expected) {
            throw expected;
          } catch (Exception ignored) {
            throw new VaultRestoreFailure(RESTORE_FAILED);
          }
          if (!state.snapshot().equals(reviewed[1]))
            throw new VaultRestoreFailure(RESTORE_CHANGED);
          var selection = state.select(decisions);
          // ADR-0031 §6: each row's kind is checked first, and the IDs every restored row will have are known before
          // any is written, so a For link can name the restored login.
          Map<String, UUID> restoredIds = new HashMap<>();
          Map<JsonNode, UUID> idFor = new IdentityHashMap<>();
          for (var operation : selection.operations()) {
            JsonNode row = operation.row();
            requireKind(row);
            UUID id = operation.targetId() == null ? UUID.randomUUID() : operation.targetId();
            idFor.put(row, id);
            if ("login".equals(VaultRestoreComparison.kindOf(row)) && row.path("id").isTextual())
              restoredIds.put(row.path("id").textValue(), id);
          }
          // Logins are written first, so a For link never names a row that is not in the database yet.
          List<VaultRestoreComparison.Operation> ordered = new java.util.ArrayList<>(selection.operations());
          ordered.sort(java.util.Comparator
            .comparing(operation -> !"login".equals(VaultRestoreComparison.kindOf(operation.row()))));
          for (var operation : ordered) {
            JsonNode row = operation.row();
            UUID id = idFor.get(row);
            String policyId = row.path("policyId").textValue();
            CredentialKind kind = CredentialKind.fromWire(VaultRestoreComparison.kindOf(row));
            VaultItem target = null;
            if (operation.targetId() != null) {
              target = em.find(VaultItem.class, id);
              if (target == null || !receiver.equals(target.getUserId()))
                throw new VaultRestoreFailure(RESTORE_CHANGED);
            }
            // Preserve historical passwords rather than applying today's receiving policy. The envelope is sealed for
            // the generation the row will have (ADR-0025 §1): 1 for a new row, one more for an overwrite.
            // ADR-0035: the row's details are sealed beside its password, for the same generation.
            VaultItemMetadata details = new VaultItemMetadata(text(row, "label"), text(row, "url"),
              text(row, "username"), itemRulesOf(row), policyId);
            VaultService.Sealed sealed = vault.sealPassword(row.path("password").textValue(), details, receiver, id,
              target == null ? 1 : VaultService.nextGeneration(target));
            if (sealed.envelope().length > 8192)
              throw new VaultRestoreFailure(RESTORE_LIMIT_EXCEEDED);
            if (target == null) {
              VaultItem created = new VaultItem(id, receiver, text(row, "label"), text(row, "url"),
                text(row, "username"), sealed.envelope(), policyId, sealed.aadVersion(), instant(row, "expiresAt"),
                instant(row, "lastRotatedAt"),
                row.path("notifyBeforeDays").isNull() ? null : row.path("notifyBeforeDays").intValue(),
                instant(row, "createdAt"), instant(row, "updatedAt"));
              created.setKind(kind);
              applyKindDetails(created, kind, row, restoredIds);
              created.setItemRules(itemRulesOf(row));
              VaultService.store(created, sealed);
              em.persist(created);
            } else {
              target.setLabel(text(row, "label"));
              target.setUrl(text(row, "url"));
              target.setUsername(text(row, "username"));
              // The comparison matched this target only within the row's own kind.
              if (!kind.wireValue().equals(target.getKind()))
                throw new VaultRestoreFailure(RESTORE_CHANGED);
              target.setPolicyId(policyId);
              applyKindDetails(target, kind, row, restoredIds);
              target.setItemRules(itemRulesOf(row));
              VaultService.store(target, sealed);
              target.setExpiresAt(instant(row, "expiresAt"));
              target.setLastRotatedAt(instant(row, "lastRotatedAt"));
              target.setNotifyBeforeDays(
                row.path("notifyBeforeDays").isNull() ? null : row.path("notifyBeforeDays").intValue());
              target.setUpdatedAt(clock.instant());
            }
          }
          // persist never merges an existing identity, including an unlikely UUID collision.
          em.flush();
          authorizationCheck.run();
          return new Result(selection.newItemCount(), selection.updatedItemCount(), selection.skippedCount(), true);
        });
      }
    } catch (VaultRestoreFailure expected) {
      throw expected;
    } catch (Exception ignored) {
      throw new VaultRestoreFailure(RESTORE_FAILED);
    } finally {
      wipe(passphrase);
    }
  }

  /**
   * ADR-0031 §6: a row of a non-login kind must carry its kind's policy ID and a secret its kind's rules accept; a row
   * without a kind is a login and must not carry a kind's policy ID. Login passwords keep their historical rules.
   */
  static void requireKind(JsonNode row) {
    CredentialKind kind;
    try {
      kind = CredentialKind.fromWire(VaultRestoreComparison.kindOf(row));
    } catch (IllegalArgumentException unknown) {
      throw new VaultRestoreFailure(RESTORE_INVALID_FILE);
    }
    String policyId = row.path("policyId").textValue();
    if (!kind.agreesWith(policyId))
      throw new VaultRestoreFailure(RESTORE_INVALID_FILE);
    requireItemRules(row, kind, policyId);
    if (kind == CredentialKind.LOGIN) {
      if (row.has("forItem") || row.has("codesLeft"))
        throw new VaultRestoreFailure(RESTORE_INVALID_FILE);
      return;
    }
    if (!CredentialKinds.validate(kind, row.path("password").textValue(), text(row, "username")).valid())
      throw new VaultRestoreFailure(RESTORE_INVALID_FILE);
    if (row.has("forItem") && kind != CredentialKind.AUTHENTICATOR_KEY && kind != CredentialKind.RECOVERY_CODES)
      throw new VaultRestoreFailure(RESTORE_INVALID_FILE);
    if (row.has("codesLeft") && kind != CredentialKind.RECOVERY_CODES)
      throw new VaultRestoreFailure(RESTORE_INVALID_FILE);
  }

  /**
   * ADR-0032 §5: an item's own rules belong to a login, must parse, and must be the string its policy ID names. A row
   * whose policy ID names item rules but carries none was exported while its stored string no longer matched; it is
   * restored without them and reads as it did at the source, with its rules unavailable.
   */
  private static void requireItemRules(JsonNode row, CredentialKind kind, String policyId) {
    JsonNode value = row.path("itemRules");
    if (value.isMissingNode())
      return;
    if (kind != CredentialKind.LOGIN || !value.isTextual())
      throw new VaultRestoreFailure(RESTORE_INVALID_FILE);
    try {
      String rules = ItemRulesText.normalize(value.textValue());
      if (rules == null || !rules.equals(value.textValue()) || !ItemRulesText.matches(policyId, rules))
        throw new VaultRestoreFailure(RESTORE_INVALID_FILE);
      PasswordRulesParser.parse(rules);
    } catch (IllegalArgumentException invalid) {
      throw new VaultRestoreFailure(RESTORE_INVALID_FILE);
    }
  }

  /** The row's own rules, already checked by {@link #requireItemRules}, or {@code null}. */
  private static String itemRulesOf(JsonNode row) {
    return row.path("itemRules").isTextual() ? row.path("itemRules").textValue() : null;
  }

  /**
   * The count of recovery codes is recounted from the restored list, never taken from the file; a For link is kept
   * only when its login is restored from the same file.
   */
  private static void applyKindDetails(VaultItem item, CredentialKind kind, JsonNode row, Map<String, UUID> restored) {
    item.setCodesLeft(kind == CredentialKind.RECOVERY_CODES
      ? CredentialKinds.recoveryCodes(row.path("password").textValue()).size()
      : null);
    item.setForItem(row.path("forItem").isTextual() ? restored.get(row.path("forItem").textValue()) : null);
  }

  private VaultExportAdmission.Lease acquire() {
    try {
      return admission.acquire();
    } catch (VaultExportFailure ignored) {
      throw new VaultRestoreFailure(RESTORE_BUSY);
    }
  }

  private void lock(UUID receiver) {
    var owner = users.findForPolicyUpdate(receiver)
      .orElseThrow(() -> new VaultRestoreFailure(RESTORE_OWNER_UNAVAILABLE));
    em.refresh(owner);
  }

  private Decoded open(UUID receiver, byte[] file, char[] passphrase, String expected) {
    if (receiver == null || !users.existsById(receiver))
      throw new VaultRestoreFailure(RESTORE_OWNER_UNAVAILABLE);
    if (file == null || file.length == 0 || file.length > EncryptedVaultBackup.MAX_FILE_BYTES)
      throw new VaultRestoreFailure(RESTORE_INVALID_FILE);
    byte[] copy = file.clone();
    ObjectNode payload = null;
    try {
      if (expected != null && !snapshot(receiver, copy).equals(expected))
        throw new VaultRestoreFailure(RESTORE_CHANGED);
      try {
        payload = (ObjectNode) backups.decrypt(copy, passphrase);
      } catch (IllegalStateException ignored) {
        throw new VaultRestoreFailure(RESTORE_BUSY);
      } catch (Exception ignored) {
        throw new VaultRestoreFailure(RESTORE_INVALID_FILE);
      }
      if (payload.path("items").isEmpty())
        throw new VaultRestoreFailure(RESTORE_EMPTY);
      return new Decoded(copy, payload);
    } catch (Exception failure) {
      Arrays.fill(copy, (byte) 0);
      if (payload != null)
        payload.removeAll();
      throw failure;
    }
  }

  private static String snapshot(UUID receiver, byte[] file) {
    try {
      var digest = MessageDigest.getInstance("SHA-256");
      digest.update("keynest.restore.file.v1\0".getBytes(StandardCharsets.US_ASCII));
      digest.update(ByteBuffer.allocate(16).putLong(receiver.getMostSignificantBits())
        .putLong(receiver.getLeastSignificantBits()).array());
      digest.update(file);
      return HexFormat.of().formatHex(digest.digest());
    } catch (Exception ignored) {
      throw new VaultRestoreFailure(RESTORE_FAILED);
    }
  }
  private static String text(JsonNode row, String field) {
    return row.path(field).isNull() ? null : row.path(field).textValue();
  }
  private static Instant instant(JsonNode row, String field) {
    String value = text(row, field);
    return value == null ? null : Instant.parse(value);
  }
  private static void wipe(char[] value) {
    if (value != null)
      Arrays.fill(value, '\0');
  }

  private static final class Decoded implements AutoCloseable {
    private final byte[] file;
    private final ObjectNode payload;
    private Decoded(byte[] file, ObjectNode payload) {
      this.file = file;
      this.payload = payload;
    }
    @Override
    public void close() {
      Arrays.fill(file, (byte) 0);
      payload.removeAll();
    }
    @Override
    public String toString() {
      return "DecodedRestore[redacted]";
    }
  }
  public record Preview(int itemCount, int newItemCount, int updatedItemCount, int skippedCount,
    List<VaultRestoreEntry> entries, List<VaultRestoreDecision> decisions, String snapshot, Instant asOf,
    boolean receivingPolicyUnchanged) {
    public Preview {
      entries = List.copyOf(entries);
      decisions = List.copyOf(decisions);
    }
    public Preview(int itemCount, String snapshot, Instant asOf, boolean receivingPolicyUnchanged) {
      this(itemCount, itemCount, 0, 0, List.of(), List.of(), snapshot, asOf, receivingPolicyUnchanged);
    }
    @Override
    public String toString() {
      return "VaultRestorePreview[redacted]";
    }
  }
  public record Result(int restoredCount, int updatedCount, int skippedCount, boolean receivingPolicyUnchanged) {
  }
}
