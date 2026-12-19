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
    and item.kind = :kind
    """)
  Stream<VaultItem> streamLoginCandidates(UUID userId, String username, String url, String kind);

  /**
   * Rows the Seal v2 migration still has to visit (ADR-0024 §5, ADR-0025 §1): not recorded as v2, or not on item AAD
   * v2.
   */
  String SEAL_MIGRATION_PENDING = """
    (item.sealVersion is null or item.sealVersion <> 2 or item.aadVersion is null or item.aadVersion <> 2)
    """;

  /**
   * Rows the Seal floor refuses (ADR-0024 §5): not recorded as v2, or not on item AAD v1 or v2 (the legacy
   * {@code policyId} AAD, or an unknown version). Rows on item AAD v1 pass, so raising the Seal floor does not wait for
   * the item AAD v2 migration.
   */
  @Query("""
    select count(item) from VaultItem item
    where item.sealVersion is null or item.sealVersion <> 2 or item.aadVersion is null or item.aadVersion not in (1, 2)
    """)
  long countSealFloorPending();

  /** Rows the item AAD floor refuses (ADR-0025 §1): any version other than item AAD v2. */
  @Query("select count(item) from VaultItem item where item.aadVersion is null or item.aadVersion <> 2")
  long countAadFloorPending();

  @Query("select item.id from VaultItem item where " + SEAL_MIGRATION_PENDING + " order by item.id")
  List<UUID> findSealMigrationCandidates(Limit limit);

  @Query("select item.id from VaultItem item where " + SEAL_MIGRATION_PENDING
    + " and item.id > :after order by item.id")
  List<UUID> findSealMigrationCandidatesAfter(UUID after, Limit limit);

  @Query("select count(item) from VaultItem item where " + SEAL_MIGRATION_PENDING)
  long countSealMigrationPending();

  /**
   * ADR-0026 §4: with data key writes the migration also moves rows whose envelope names the legacy key (or has not
   * been recorded yet) to the owner's data key. One target per row: Seal v2, item AAD v2, data key.
   */
  String DATA_KEY_MIGRATION_PENDING = "(" + SEAL_MIGRATION_PENDING
    + " or item.dataKeySealed is null or item.dataKeySealed = false)";

  @Query("select item.id from VaultItem item where " + DATA_KEY_MIGRATION_PENDING + " order by item.id")
  List<UUID> findDataKeyMigrationCandidates(Limit limit);

  @Query("select item.id from VaultItem item where " + DATA_KEY_MIGRATION_PENDING
    + " and item.id > :after order by item.id")
  List<UUID> findDataKeyMigrationCandidatesAfter(UUID after, Limit limit);

  @Query("select count(item) from VaultItem item where " + DATA_KEY_MIGRATION_PENDING)
  long countDataKeyMigrationPending();

  /** One stored envelope: the item ID and its bytes, for scans that read only the envelope's key ID. */
  interface EnvelopeRow {
    UUID getId();

    byte[] getEnvelopeBytes();
  }

  /** The envelopes of one user's items, for the data key reseal (ADR-0026 §3). */
  @Query("select item.id as id, item.envelopeBytes as envelopeBytes from VaultItem item where item.userId = :userId "
    + "order by item.id")
  List<EnvelopeRow> findEnvelopesByUserId(UUID userId);

  /** The stored kind of one owned item, read without loading the entity (ADR-0031 §4: before the owner lock). */
  @Query("select item.kind from VaultItem item where item.id = :id and item.userId = :userId")
  Optional<String> findKindByIdAndUserId(UUID id, UUID userId);

  @Query("select item.userId from VaultItem item where item.id = :id")
  Optional<UUID> findOwnerIdById(UUID id);
}
