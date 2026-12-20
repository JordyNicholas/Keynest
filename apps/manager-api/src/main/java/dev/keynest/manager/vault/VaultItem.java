package dev.keynest.manager.vault;

import dev.keynest.manager.keyring.VaultKeys;
import dev.keynest.policy.kind.CredentialKind;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EntityListeners;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.UUID;

@Entity
@Table(name = "vault_items")
@EntityListeners(VaultItemAnchorListener.class)
public class VaultItem {

  @Id
  private UUID id;

  @Column(name = "user_id", nullable = false)
  private UUID userId;

  @Column(nullable = false, length = 200)
  private String label;

  @Column(length = 2000)
  private String url;

  @Column(length = 320)
  private String username;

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

  public UUID getId() {
    return id;
  }

  public UUID getUserId() {
    return userId;
  }

  public String getLabel() {
    return label;
  }

  public void setLabel(String label) {
    this.label = label;
  }

  public String getUrl() {
    return url;
  }

  public void setUrl(String url) {
    this.url = url;
  }

  public String getUsername() {
    return username;
  }

  public void setUsername(String username) {
    this.username = username;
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
    this.dataKeySealed = VaultKeys.namesDataKey(envelopeBytes);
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

  public String getPolicyId() {
    return policyId;
  }

  public void setPolicyId(String policyId) {
    this.policyId = policyId;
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
    return itemRules;
  }

  /** Set together with the policy ID that names its digest, or cleared (ADR-0032 §5). */
  void setItemRules(String itemRules) {
    this.itemRules = itemRules;
  }
}
