package dev.keynest.manager.vault;

import org.springframework.data.domain.Limit;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface VaultItemRepository extends JpaRepository<VaultItem, UUID> {
  List<VaultItem> findByUserIdOrderByUpdatedAtDesc(UUID userId);

  Optional<VaultItem> findByIdAndUserId(UUID id, UUID userId);

  /** ADR-0036 §2: the owner's item, only while it is in the Vault, not in Recently deleted. */
  Optional<VaultItem> findByIdAndUserIdAndDeletedAtIsNull(UUID id, UUID userId);

  /** ADR-0036 §2: 1 when the owner's item is in Recently deleted, read without loading the entity. */
  @Query("select count(item) from VaultItem item where item.id = :id and item.userId = :userId "
    + "and item.deletedAt is not null")
  long countDeleted(UUID id, UUID userId);

  /** ADR-0036 §4: owners with items deleted before {@code cutoff} whose ID follows {@code after}. */
  @Query("select distinct item.userId from VaultItem item where item.deletedAt < :cutoff and item.userId > :after "
    + "order by item.userId")
  List<UUID> findOwnersWithDeletedBeforeAfter(java.time.Instant cutoff, UUID after, Limit limit);

  /** ADR-0036 §3: the owner's items in Recently deleted among {@code ids}. */
  List<VaultItem> findByUserIdAndIdInAndDeletedAtIsNotNull(UUID userId, Collection<UUID> ids);

  /** ADR-0036 §3: every item of the owner in Recently deleted, for Empty, oldest first, then by ID. */
  List<VaultItem> findByUserIdAndDeletedAtIsNotNullOrderByDeletedAtAscIdAsc(UUID userId, Limit limit);

  /**
   * ADR-0036 §2: drops the reminders not yet sent for these items, so recovering one queues its reminder again; the
   * record of reminders already sent stays, so none is sent twice.
   */
  @Modifying(flushAutomatically = true)
  @Query(value = "DELETE FROM expiry_notification_outbox WHERE vault_item_id IN (:ids) AND status IN ('PENDING', 'CLAIMED')", nativeQuery = true)
  int dropPendingReminders(Collection<UUID> ids);

  /** ADR-0036 §4: owners with items deleted before {@code cutoff}, for the purge job. */
  @Query("select distinct item.userId from VaultItem item where item.deletedAt < :cutoff order by item.userId")
  List<UUID> findOwnersWithDeletedBefore(java.time.Instant cutoff, Limit limit);

  /** ADR-0036 §4: the IDs alone, oldest first, so an item that can't be loaded can be skipped. */
  @Query("select item.id from VaultItem item where item.userId = :owner and item.deletedAt < :cutoff "
    + "order by item.deletedAt, item.id")
  List<UUID> findDeletedIdsBefore(UUID owner, java.time.Instant cutoff, Limit limit);

  /** ADR-0036 §4: one owner's items deleted before {@code cutoff}, oldest first. */
  @Query("select item from VaultItem item where item.userId = :owner and item.deletedAt < :cutoff "
    + "order by item.deletedAt, item.id")
  List<VaultItem> findDeletedBefore(UUID owner, java.time.Instant cutoff, Limit limit);

  /**
   * The owner's items that link to one of {@code ids} (ADR-0031 §3), so deleting a login clears their link through the
   * entity and the rollback anchor records it (ADR-0035 §5 covers the link).
   */
  List<VaultItem> findByUserIdAndForItemIn(UUID userId, Collection<UUID> ids);

  /** Owner-scoped batch read: ids owned by another account are simply absent. */
  List<VaultItem> findByUserIdAndIdIn(UUID userId, Collection<UUID> ids);

  /**
   * Rows the Seal v2 migration still has to visit (ADR-0024 §5, ADR-0025 §1): not recorded as v2, or not on item AAD
   * v2 or v3 (ADR-0035 §3, which the metadata job moves between).
   */
  String SEAL_MIGRATION_PENDING = """
    (item.sealVersion is null or item.sealVersion <> 2 or item.aadVersion is null or item.aadVersion not in (2, 3))
    """;

  /**
   * Rows the Seal floor refuses (ADR-0024 §5): not recorded as v2, or not on item AAD v1, v2 or v3 (the legacy
   * {@code policyId} AAD, or an unknown version). Rows on item AAD v1 pass, so raising the Seal floor does not wait for
   * the item AAD v2 migration.
   */
  @Query("""
    select count(item) from VaultItem item
    where item.sealVersion is null or item.sealVersion <> 2 or item.aadVersion is null
    or item.aadVersion not in (1, 2, 3)
    """)
  long countSealFloorPending();

  /** Rows the item AAD floor refuses (ADR-0025 §1): any version other than item AAD v2 or v3 (ADR-0035 §3). */
  @Query("select count(item) from VaultItem item where item.aadVersion is null or item.aadVersion not in (2, 3)")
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

  /**
   * One stored row's envelopes: the item ID, the password envelope's bytes and the sealed metadata's (ADR-0035 §5,
   * {@code null} for plain metadata), for scans that read only the envelopes' key IDs.
   */
  interface EnvelopeRow {
    UUID getId();

    byte[] getEnvelopeBytes();

    byte[] getMetadataEnvelope();
  }

  /** The envelopes of one user's items, for the data key reseal (ADR-0026 §3). */
  @Query("select item.id as id, item.envelopeBytes as envelopeBytes, item.metadataEnvelope as metadataEnvelope "
    + "from VaultItem item where item.userId = :userId order by item.id")
  List<EnvelopeRow> findEnvelopesByUserId(UUID userId);

  /**
   * ADR-0035 §6: rows whose metadata is not sealed yet. With data key writes ({@code dataKeys}) only rows already on a
   * data key: the keyring migration moves the others first.
   */
  String METADATA_SEAL_PENDING = """
    (item.metadataEnvelope is null and (:dataKeys = false or item.dataKeySealed = true))
    """;

  @Query("select item.id from VaultItem item where " + METADATA_SEAL_PENDING + " order by item.id")
  List<UUID> findMetadataSealCandidates(boolean dataKeys, Limit limit);

  @Query("select item.id from VaultItem item where " + METADATA_SEAL_PENDING + " and item.id > :after order by item.id")
  List<UUID> findMetadataSealCandidatesAfter(boolean dataKeys, UUID after, Limit limit);

  /** ADR-0035 §6: every row whose metadata is not sealed, whether or not the job can seal it yet. */
  @Query("select count(item) from VaultItem item where item.metadataEnvelope is null")
  long countMetadataNotSealed();

  /** ADR-0035 §7: in the plain-again mode, rows whose metadata is still sealed. */
  @Query("select item.id from VaultItem item where item.metadataEnvelope is not null order by item.id")
  List<UUID> findMetadataPlainCandidates(Limit limit);

  @Query("select item.id from VaultItem item where item.metadataEnvelope is not null and item.id > :after "
    + "order by item.id")
  List<UUID> findMetadataPlainCandidatesAfter(UUID after, Limit limit);

  @Query("select count(item) from VaultItem item where item.metadataEnvelope is not null")
  long countMetadataSealed();

  /** The stored kind of one owned item, read without loading the entity (ADR-0031 §4: before the owner lock). */
  @Query("select item.kind from VaultItem item where item.id = :id and item.userId = :userId and item.deletedAt is null")
  Optional<String> findKindByIdAndUserId(UUID id, UUID userId);

  @Query("select item.userId from VaultItem item where item.id = :id")
  Optional<UUID> findOwnerIdById(UUID id);
}
