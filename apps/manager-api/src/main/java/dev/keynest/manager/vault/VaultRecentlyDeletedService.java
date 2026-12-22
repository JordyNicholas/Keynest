package dev.keynest.manager.vault;

import dev.keynest.manager.auth.UserAccount;
import dev.keynest.manager.config.VaultKeyProperties;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * ADR-0036 §3: the owner's Recently deleted list. Each item shows its label, kind, when it was deleted and when the purge
 * job will delete it for good, computed from the retention setting in force; the anchor checks every listed row.
 */
@Service
public class VaultRecentlyDeletedService {
  private final VaultMetadataQueries queries;
  private final VaultAnchor anchor;
  private final Clock clock;
  private final Duration retention;

  @Autowired
  VaultRecentlyDeletedService(VaultMetadataQueries queries, VaultAnchor anchor, VaultKeyProperties properties) {
    this(queries, anchor, properties, Clock.systemUTC());
  }

  VaultRecentlyDeletedService(VaultMetadataQueries queries, VaultAnchor anchor, VaultKeyProperties properties,
    Clock clock) {
    this.queries = queries;
    this.anchor = anchor;
    this.clock = clock;
    this.retention = Duration.ofDays(properties.getRecentlyDeleted().getDays());
  }

  @Transactional(readOnly = true)
  public Listing list(UserAccount owner) {
    List<VaultMetadataQueries.Listed> rows = queries.deleted(owner.getId());
    Map<UUID, VaultAnchor.Mismatch> mismatched = anchor.checkListed(owner.getId(),
      rows.stream().map(VaultMetadataQueries.Listed::row).toList());
    List<Item> items = new ArrayList<>();
    for (VaultMetadataQueries.Listed row : rows) {
      Instant deletedAt = row.row().deletedAt();
      Instant purgeAt = deletedAt.plus(retention);
      if (mismatched.containsKey(row.row().id()))
        items.add(
          new Item(row.row().id(), null, null, deletedAt, purgeAt, true, VaultService.VaultItemView.ROLLBACK_ANCHOR));
      else if (row.metadata() == null)
        items.add(new Item(row.row().id(), null, row.kind(), deletedAt, purgeAt, true,
          VaultService.VaultItemView.METADATA_UNREADABLE));
      else
        items.add(new Item(row.row().id(), row.metadata().label(), row.kind(), deletedAt, purgeAt, false, null));
    }
    return new Listing(clock.instant(), retention.toDays(), items);
  }

  /** {@code label} is {@code null} when the item is unavailable, as in the Vault list. */
  public record Item(UUID id, String label, String kind, Instant deletedAt, Instant purgeAt, boolean unavailable,
    String unavailableReason) {
    @Override
    public String toString() {
      return "Item[redacted]";
    }
  }

  public record Listing(Instant asOf, long retentionDays, List<Item> items) {
  }
}
