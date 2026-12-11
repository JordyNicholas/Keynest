package dev.keynest.manager.vault;

import org.springframework.data.domain.Limit;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;

public interface VaultItemRepository extends JpaRepository<VaultItem, UUID> {
  List<VaultItem> findByUserIdOrderByUpdatedAtDesc(UUID userId);

  Optional<VaultItem> findByIdAndUserId(UUID id, UUID userId);

  /** Owner-scoped batch read: ids owned by another account are simply absent. */
  List<VaultItem> findByUserIdAndIdIn(UUID userId, Collection<UUID> ids);

  @Query("""
    select item from VaultItem item where item.userId = :userId
    and coalesce(trim(item.username), '') = :username
    and coalesce(trim(item.url), '') = :url
    """)
  Stream<VaultItem> streamLoginCandidates(UUID userId, String username, String url);

  /** Rows the Seal v2 migration still has to visit (ADR-0024 §5): not recorded as v2, or not on item AAD v1. */
  String SEAL_MIGRATION_PENDING = """
    (item.sealVersion is null or item.sealVersion <> 2 or item.aadVersion is null or item.aadVersion <> 1)
    """;

  @Query("select item.id from VaultItem item where " + SEAL_MIGRATION_PENDING + " order by item.id")
  List<UUID> findSealMigrationCandidates(Limit limit);

  @Query("select item.id from VaultItem item where " + SEAL_MIGRATION_PENDING
    + " and item.id > :after order by item.id")
  List<UUID> findSealMigrationCandidatesAfter(UUID after, Limit limit);

  @Query("select count(item) from VaultItem item where " + SEAL_MIGRATION_PENDING)
  long countSealMigrationPending();

  @Query("select item.userId from VaultItem item where item.id = :id")
  Optional<UUID> findOwnerIdById(UUID id);
}
