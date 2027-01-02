package dev.keynest.manager.vault;

import dev.keynest.manager.keyring.DataKeyWrapFailure;
import dev.keynest.manager.keyring.VaultKeys;
import dev.keynest.policy.kind.CredentialKind;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collection;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * The Vault's side of a run token (ADR-0043 §3 and §4) and of an agent's run (ADR-0047 §5): which of an owner's items it may cover, and their secrets, with
 * the checks a reveal makes. An item that fails a check is named rather than thrown for, so the caller can tell the owner
 * about all of them at once. What isn't about one item, such as an anchor that can't answer, reaches the caller as it is.
 */
@Service
public class VaultRunItems {
  /** Never an authenticator key or recovery codes: a script must not hold a password and its second factor. */
  private static final Set<CredentialKind> KINDS = EnumSet.of(CredentialKind.LOGIN, CredentialKind.API_TOKEN,
    CredentialKind.BACKUP_PASSPHRASE);
  /** ADR-0047 §2: an agent's task gets website passwords and API tokens only. */
  private static final Set<CredentialKind> TASK_KINDS = EnumSet.of(CredentialKind.LOGIN, CredentialKind.API_TOKEN);

  /** The secrets of the items that passed every check, and the items that didn't. */
  public record Opened(Map<UUID, String> secrets, Set<UUID> unavailable) {
    public Opened {
      secrets = Map.copyOf(secrets);
      unavailable = Set.copyOf(unavailable);
    }

    @Override
    public String toString() {
      return "OpenedRunItems[redacted]";
    }
  }

  /** An item as it is now. Any change to its content changes one of the last two. */
  public record TaskLogin(String title, long generation, Instant changedAt) {
    private static TaskLogin of(VaultItem item) {
      return new TaskLogin(item.getLabel() == null ? "" : item.getLabel(), item.getGeneration(), item.getUpdatedAt());
    }

    @Override
    public String toString() {
      return "TaskLogin[redacted]";
    }
  }

  private final VaultItemRepository items;
  private final VaultAnchor anchor;
  private final VaultService vault;
  private final VaultKeys keys;

  VaultRunItems(VaultItemRepository items, VaultAnchor anchor, VaultService vault, VaultKeys keys) {
    this.items = items;
    this.anchor = anchor;
    this.vault = vault;
    this.keys = keys;
  }

  /** Which of {@code ids} a run token of this owner may not cover, without opening any secret. */
  @Transactional(propagation = Propagation.MANDATORY)
  public Set<UUID> refused(UUID owner, Collection<UUID> ids) {
    Set<UUID> refused = new HashSet<>(ids);
    refused.removeAll(usable(owner, ids, KINDS).keySet());
    return refused;
  }

  /** Which of {@code ids} may not be a login of an agent's task (ADR-0047 §2), without opening any secret. */
  @Transactional(propagation = Propagation.MANDATORY)
  public Set<UUID> refusedForTask(UUID owner, Collection<UUID> ids) {
    Set<UUID> refused = new HashSet<>(ids);
    refused.removeAll(usable(owner, ids, TASK_KINDS).keySet());
    return refused;
  }

  /** Those of {@code ids} that may be a login of an agent's task now, without opening any secret. */
  @Transactional(propagation = Propagation.MANDATORY)
  public Map<UUID, TaskLogin> forTask(UUID owner, Collection<UUID> ids) {
    Map<UUID, TaskLogin> logins = new HashMap<>();
    usable(owner, ids, TASK_KINDS).forEach((id, item) -> logins.put(id, TaskLogin.of(item)));
    return logins;
  }

  /**
   * Opens the logins of an approved run (ADR-0047 §5), in the transaction that hands them over. An item that isn't exactly
   * what the owner approved is unavailable.
   */
  @Transactional(propagation = Propagation.MANDATORY)
  public Opened openForTask(UUID owner, Map<UUID, TaskLogin> approved) {
    Map<UUID, VaultItem> usable = usable(owner, approved.keySet(), TASK_KINDS);
    usable.values().removeIf(item -> !TaskLogin.of(item).equals(approved.get(item.getId())));
    return open(approved.keySet(), usable);
  }

  /** Opens the items, in the transaction that checked the token. */
  @Transactional(propagation = Propagation.MANDATORY)
  public Opened open(UUID owner, Collection<UUID> ids) {
    return open(ids, usable(owner, ids, KINDS));
  }

  private Opened open(Collection<UUID> ids, Map<UUID, VaultItem> usable) {
    Map<UUID, String> secrets = new HashMap<>();
    Set<UUID> unavailable = new HashSet<>();
    for (UUID id : ids) {
      VaultItem item = usable.get(id);
      if (item == null) {
        unavailable.add(id);
        continue;
      }
      try {
        secrets.put(id, vault.openPassword(item));
      } catch (DataKeyWrapFailure refused) {
        if (!aboutTheItem(refused))
          throw refused;
        unavailable.add(id);
      } catch (IllegalArgumentException damaged) {
        // Below a Seal or AAD floor, or an envelope that fails or is malformed.
        unavailable.add(id);
      }
    }
    return new Opened(secrets, unavailable);
  }

  /** The owner's items among {@code ids} that are in the Vault, match the anchor and are of one of these kinds. */
  private Map<UUID, VaultItem> usable(UUID owner, Collection<UUID> ids, Set<CredentialKind> kinds) {
    Map<UUID, VaultAnchor.Mismatch> mismatched = new HashMap<>();
    Map<UUID, VaultItem> usable = new HashMap<>();
    for (VaultItem item : anchor.listing(mismatched, () -> items.findByUserIdAndIdIn(owner, ids))) {
      if (mismatched.containsKey(item.getId()) || item.isDeleted())
        continue;
      if (item.isMetadataUnreadable())
        requireKeyring(owner, item);
      else if (VaultItemKinds.agrees(item) && kinds.contains(VaultItemKinds.require(item)))
        usable.put(item.getId(), item);
    }
    return usable;
  }

  /** Loading an item hides why its details didn't open: when the keyring couldn't answer, that isn't the item's fault. */
  private void requireKeyring(UUID owner, VaultItem item) {
    if (item.getMetadataEnvelope() == null)
      return;
    try {
      Arrays.fill(keys.forRead(owner, item.getMetadataEnvelope()), (byte) 0);
    } catch (DataKeyWrapFailure refused) {
      if (!aboutTheItem(refused))
        throw refused;
    } catch (IllegalArgumentException malformed) {
      // The envelope itself is damaged, so the item is.
    }
  }

  /** A key this item names and its owner doesn't have, or may not use any more; anything else is the keyring's fault. */
  private static boolean aboutTheItem(DataKeyWrapFailure refused) {
    return switch (refused.reason()) {
      case UNKNOWN_DATA_KEY, WRONG_KEY_KIND, NO_LEGACY_KEY, LEGACY_FLOOR -> true;
      case UNKNOWN_MASTER_KEY, MALFORMED, AUTHENTICATION -> false;
    };
  }
}
