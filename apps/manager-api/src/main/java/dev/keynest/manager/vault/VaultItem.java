package dev.keynest.manager.vault;

import dev.keynest.manager.keyring.VaultKeys;
import dev.keynest.policy.kind.CredentialKind;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EntityListeners;
import jakarta.persistence.Id;
import jakarta.persistence.PostLoad;
import jakarta.persistence.PostPersist;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;
import org.jspecify.annotations.NonNull;
import org.springframework.data.domain.Persistable;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.UUID;

@Entity
@Table(name = "vault_items")
@EntityListeners({VaultItemAnchorListener.class, VaultItemMetadataListener.class})
public class VaultItem implements Persistable<UUID> {

  @Id
  private UUID id;

  @Column(name = "user_id", nullable = false)
  private UUID userId;

  /**
   * The plain columns ADR-0035 §1 empties: {@code label}, {@code url}, {@code username} and {@code item_rules} are NULL
   * once the row holds {@link #metadataEnvelope}, and {@code policy_id} keeps only the ID's family (§3). The getters
   * below return the item's details from {@link #metadata}, which holds what was opened or set.
   */
  @Column(length = 200)
  private String label;

  @Column(length = 2000)
  private String url;

  @Column(length = 320)
  private String username;

  /** ADR-0035 §1: the sealed metadata, or {@code null} for a row with plain metadata. */
  @JdbcTypeCode(SqlTypes.VARBINARY)
  @Column(name = "metadata_envelope", length = 32768)
  private byte[] metadataEnvelope;

  /** The item's details: opened from {@link #metadataEnvelope} or read from the plain columns, and as set since. */
  @Transient
  private VaultItemMetadata metadata;

  /**
   * The generation the stored metadata belongs to: the loaded generation, or the one it was last sealed or written for.
   * A row with sealed metadata is written only when this is its generation (ADR-0035 §1): a new password envelope always
   * comes with metadata sealed for the same generation.
   */
  @Transient
  private long metadataGeneration = -1;

  /** Whether the sealed metadata failed to open, or a plain row is refused by the metadata floor (ADR-0035 §6). */
  @Transient
  private boolean metadataUnreadable;

  /**
   * Whether this instance was created here and not saved yet. Saving it then persists this very instance rather than
   * merging a copy, so the details held in memory (ADR-0035) are the ones written.
   */
  @Transient
  private boolean newItem;

  @JdbcTypeCode(SqlTypes.VARBINARY)
  @Column(name = "envelope_bytes", nullable = false, length = 8192)
  private byte[] envelopeBytes;

  @Column(name = "policy_id", nullable = false, length = 120)
  private String policyId;

  @Column(name = "aad_version")
  private Integer aadVersion;

  /** Seal format of {@link #envelopeBytes} (ADR-0024), derived whenever the envelope is set. Bookkeeping only. */
  @Column(name = "seal_version")
  private Short sealVersion;

  @Column(name = "data_key_sealed")
  private Boolean dataKeySealed;

  /**
   * ADR-0025 §1: starts at 1 and rises by one whenever a write seals a new envelope, in the same transaction. The rollback
   * anchor records it.
   */
  @Column(name = "generation", nullable = false)
  private long generation = 1;

  @Column(name = "expires_at")
  private Instant expiresAt;

  @Column(name = "last_rotated_at")
  private Instant lastRotatedAt;

  @Column(name = "notify_before_days")
  private Integer notifyBeforeDays;

  /** ADR-0036 §1: when the item was moved to Recently deleted; {@code null} for an item in the Vault. */
  @Column(name = "deleted_at")
  private Instant deletedAt;

  /** ADR-0031 §1: the kind of secret, fixed when the item is created ({@code login} for every older row). */
  @Column(name = "kind", nullable = false, length = 32)
  private String kind = CredentialKind.LOGIN.wireValue();

  /** ADR-0031 §5: recovery codes left in the sealed list; {@code null} for every other kind. */
  @Column(name = "codes_left")
  private Integer codesLeft;

  /** ADR-0031 §3: the login item an authenticator key or recovery codes belong to, or {@code null}. */
  @Column(name = "for_item")
  private UUID forItem;

  /**
   * ADR-0032 §5: the owner's own Password Rules string for this website-password item, or {@code null}. It is used only
   * while the row's policy ID names its digest ({@link dev.keynest.manager.policy.ItemRulesText#matches}).
   */
  @Column(name = "item_rules", length = 2048)
  private String itemRules;

  @Column(name = "created_at", nullable = false)
  private Instant createdAt;

  @Column(name = "updated_at", nullable = false)
  private Instant updatedAt;

  protected VaultItem() {
  }

  public VaultItem(UUID id, UUID userId, String label, String url, String username, byte[] envelopeBytes,
    String policyId, Integer aadVersion, Instant expiresAt, Instant lastRotatedAt, Integer notifyBeforeDays,
    Instant createdAt, Instant updatedAt) {
    this.id = id;
    this.userId = userId;
    // A new row holds plain details for generation 1 until a write seals them (ADR-0035): VaultService.store seals
    // them for every item the API creates, and the metadata job seals any other.
    this.metadata = new VaultItemMetadata(label, url, username, null, policyId);
    this.metadataGeneration = this.generation;
    this.newItem = true;
    this.label = label;
    this.url = url;
    this.username = username;
    this.envelopeBytes = envelopeBytes;
    this.sealVersion = sealVersionOf(envelopeBytes);
    this.dataKeySealed = VaultKeys.namesDataKey(envelopeBytes);
    this.policyId = policyId;
    this.aadVersion = aadVersion;
    this.expiresAt = stored(expiresAt);
    this.lastRotatedAt = stored(lastRotatedAt);
    this.notifyBeforeDays = notifyBeforeDays;
    this.createdAt = stored(createdAt);
    this.updatedAt = stored(updatedAt);
  }

  /** Never null: every item gets its ID when it is created (Persistable's contract allows null, which this never is). */
  @Override
  public @NonNull UUID getId() {
    return id;
  }

  @Override
  public boolean isNew() {
    return newItem;
  }

  @PostPersist
  @PostLoad
  void saved() {
    newItem = false;
  }

  public UUID getUserId() {
    return userId;
  }

  public String getLabel() {
    return metadata().label();
  }

  public void setLabel(String label) {
    changeMetadata(new VaultItemMetadata(label, getUrl(), getUsername(), getItemRules(), getPolicyId()));
  }

  public String getUrl() {
    return metadata().url();
  }

  public void setUrl(String url) {
    changeMetadata(new VaultItemMetadata(getLabel(), url, getUsername(), getItemRules(), getPolicyId()));
  }

  public String getUsername() {
    return metadata().username();
  }

  public void setUsername(String username) {
    changeMetadata(new VaultItemMetadata(getLabel(), getUrl(), username, getItemRules(), getPolicyId()));
  }

  private VaultItemMetadata metadata() {
    if (metadataUnreadable)
      throw new VaultItemMetadataUnreadable();
    if (metadata == null)
      throw new IllegalStateException("vault item metadata was not opened");
    return metadata;
  }

  /**
   * A detail changed: kept in memory until the write seals it with the next password envelope, or writes it plain in
   * the plain-again mode (ADR-0035 §1, §7). The plain columns do not change here, so a flush before that write puts no
   * new detail in the clear. Every writer ends with {@code VaultService.store}.
   */
  private void changeMetadata(VaultItemMetadata changed) {
    metadata = changed;
  }

  private void copyToPlainColumns(VaultItemMetadata details) {
    label = details.label();
    url = details.url();
    username = details.username();
    itemRules = details.itemRules();
    policyId = details.policyId();
  }

  /** ADR-0035: the sealed metadata as stored, or {@code null} for a row with plain metadata. */
  byte[] getMetadataEnvelope() {
    return metadataEnvelope;
  }

  /** Whether the item's details cannot be read: the sealed metadata failed to open, or the metadata floor refuses it. */
  public boolean isMetadataUnreadable() {
    return metadataUnreadable;
  }

  /** The generation the stored metadata belongs to (ADR-0035 §1). */
  long getMetadataGeneration() {
    return metadataGeneration;
  }

  /** The stored plain columns, for the rollback anchor's details digest (ADR-0025 §2, ADR-0035 §5). */
  String plainLabel() {
    return label;
  }

  String plainUrl() {
    return url;
  }

  String plainUsername() {
    return username;
  }

  String plainItemRules() {
    return itemRules;
  }

  /** The stored {@code policy_id} column: the family for a sealed row (ADR-0035 §3), the full ID otherwise. */
  String storedPolicyId() {
    return policyId;
  }

  /** Loaded with sealed metadata that opened (ADR-0035 §1), for the loaded generation. */
  void metadataOpened(VaultItemMetadata opened) {
    metadata = opened;
    metadataGeneration = generation;
    metadataUnreadable = false;
  }

  /** Loaded with plain metadata, which the metadata floor allows. */
  void metadataFromPlainColumns() {
    metadataOpened(new VaultItemMetadata(label, url, username, itemRules, policyId));
  }

  /**
   * Loaded with metadata that does not open, or plain metadata the floor refuses: no detail is shown or sealed again. The
   * row's plain columns may still change (a cleared link, a deletion), as long as its password does not.
   */
  void metadataRefused() {
    metadata = null;
    metadataGeneration = generation;
    metadataUnreadable = true;
  }

  /**
   * ADR-0035 §1: the row's details are now held sealed in {@code envelope}, for the row's current generation. The plain
   * columns are emptied and {@code policy_id} keeps the family.
   */
  void storeSealedMetadata(byte[] envelope) {
    VaultItemMetadata details = metadata();
    metadataEnvelope = envelope;
    dataKeySealed = onDataKey();
    label = null;
    url = null;
    username = null;
    itemRules = null;
    policyId = PolicyFamilies.of(details.policyId());
    metadataGeneration = generation;
  }

  /** ADR-0035 §7: the row's details are now held in the plain columns, and no sealed metadata is kept. */
  void storePlainMetadata() {
    VaultItemMetadata details = metadata();
    metadataEnvelope = null;
    copyToPlainColumns(details);
    metadataGeneration = generation;
    dataKeySealed = onDataKey();
  }

  public Instant getDeletedAt() {
    return deletedAt;
  }

  /** Whether the item is in Recently deleted (ADR-0036). */
  public boolean isDeleted() {
    return deletedAt != null;
  }

  /** ADR-0036 §1: moves the item to Recently deleted; nothing else about the row changes. */
  void moveToRecentlyDeleted(Instant now) {
    deletedAt = stored(now);
  }

  /** ADR-0036 §3: brings the item back to the Vault. */
  void recover() {
    deletedAt = null;
  }

  public byte[] getEnvelopeBytes() {
    return envelopeBytes;
  }

  /** Sets the envelope; a different envelope raises the generation by one (ADR-0025 §1). */
  public void setEnvelopeBytes(byte[] envelopeBytes) {
    if (!Arrays.equals(this.envelopeBytes, envelopeBytes))
      generation = Math.addExact(generation, 1);
    this.envelopeBytes = envelopeBytes;
    this.sealVersion = sealVersionOf(envelopeBytes);
    this.dataKeySealed = onDataKey();
  }

  /**
   * Whether the password envelope, and the sealed metadata when there is one, name a per-user data key (ADR-0026 §4,
   * ADR-0035 §5), read from the bytes. {@code data_key_sealed} records it.
   */
  boolean onDataKey() {
    return VaultKeys.namesDataKey(envelopeBytes)
      && (metadataEnvelope == null || VaultKeys.namesDataKey(metadataEnvelope));
  }

  /** Whether the envelope names a per-user data key (ADR-0026 §4); null until recorded. Bookkeeping only. */
  public Boolean getDataKeySealed() {
    return dataKeySealed;
  }

  public long getGeneration() {
    return generation;
  }

  public Short getSealVersion() {
    return sealVersion;
  }

  /** 1 or 2 for a Seal v1 or v2 first byte, otherwise null (the read path refuses such bytes anyway). */
  static Short sealVersionOf(byte[] envelope) {
    if (envelope == null || envelope.length == 0)
      return null;
    return envelope[0] == 1 || envelope[0] == 2 ? (short) envelope[0] : null;
  }

  /** The full policy ID: from the sealed metadata, or the plain column for a row with plain metadata. */
  public String getPolicyId() {
    return metadata().policyId();
  }

  public void setPolicyId(String policyId) {
    changeMetadata(new VaultItemMetadata(getLabel(), getUrl(), getUsername(), getItemRules(), policyId));
  }

  public Integer getAadVersion() {
    return aadVersion;
  }

  public void setAadVersion(Integer aadVersion) {
    this.aadVersion = aadVersion;
  }

  public Instant getExpiresAt() {
    return expiresAt;
  }

  public void setExpiresAt(Instant expiresAt) {
    this.expiresAt = stored(expiresAt);
  }

  public Instant getLastRotatedAt() {
    return lastRotatedAt;
  }

  public void setLastRotatedAt(Instant lastRotatedAt) {
    this.lastRotatedAt = stored(lastRotatedAt);
  }

  public Integer getNotifyBeforeDays() {
    return notifyBeforeDays;
  }

  public void setNotifyBeforeDays(Integer notifyBeforeDays) {
    this.notifyBeforeDays = notifyBeforeDays;
  }

  public Instant getCreatedAt() {
    return createdAt;
  }

  public Instant getUpdatedAt() {
    return updatedAt;
  }

  public void setUpdatedAt(Instant updatedAt) {
    this.updatedAt = stored(updatedAt);
  }

  /**
   * The value as the database keeps it: UTC microseconds, the precision PostgreSQL stores (ADR-0025 §2). The anchor's
   * details digest is computed from these values, so a row read back gives the same digest as the one written.
   */
  static Instant stored(Instant value) {
    return value == null ? null : value.truncatedTo(ChronoUnit.MICROS);
  }

  /** The stored kind; an unknown value (only a database writer could store one) is refused by the read paths. */
  public String getKind() {
    return kind;
  }

  /** Set once, before the row is first saved (ADR-0031 §1: the kind never changes afterwards). */
  void setKind(CredentialKind kind) {
    this.kind = kind.wireValue();
  }

  public Integer getCodesLeft() {
    return codesLeft;
  }

  void setCodesLeft(Integer codesLeft) {
    this.codesLeft = codesLeft;
  }

  public UUID getForItem() {
    return forItem;
  }

  void setForItem(UUID forItem) {
    this.forItem = forItem;
  }

  /** The stored rules string, whether or not it still matches the policy ID. */
  public String getItemRules() {
    return metadata().itemRules();
  }

  /** Set together with the policy ID that names its digest, or cleared (ADR-0032 §5). */
  void setItemRules(String itemRules) {
    changeMetadata(new VaultItemMetadata(getLabel(), getUrl(), getUsername(), itemRules, getPolicyId()));
  }
}
