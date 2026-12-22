package dev.keynest.manager.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "keynest.vault")
public class VaultKeyProperties {

  public static final String DEMO_KEY_HEX = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

  /** 32-byte AES key as hex (64 hex chars). */
  private String keyHex = DEMO_KEY_HEX;
  private String keyId = "vault-v1";
  private boolean allowDemoKey;
  /**
   * Seal format for new vault writes (ADR-0024). {@code v1} stays the default until the rollout evidence exists; reads
   * accept both formats either way.
   */
  private SealWriteFormat sealFormat = SealWriteFormat.V1;
  /**
   * Lowest Seal format Manager accepts when reading vault envelopes (ADR-0024 §5). Operator configuration only, so a
   * database writer cannot lower it. {@code v2} refuses v1 envelopes and needs the v2 writer and a finished migration.
   */
  private SealWriteFormat sealFloor = SealWriteFormat.V1;
  /**
   * Lowest item AAD version Manager accepts when reading vault envelopes (ADR-0025 §1). Operator configuration only, so
   * a database writer cannot lower it. {@code v2} refuses rows below item AAD v2 and needs {@code seal-floor=v2} and a
   * finished migration.
   */
  private AadFloor aadFloor = AadFloor.V1;

  /**
   * ADR-0033 §5 (T05): with the keyring on, Manager raises the Seal, item AAD and legacy floors itself once no stored row
   * is below them, and records it in the state directory so they are never lowered. {@code false} uses only the
   * settings above and ignores the record, for a deliberate rollback rehearsal.
   */
  private boolean automaticFloors = true;
  /**
   * ADR-0035: {@code sealed} (the default) seals each item's label, URL, username, own rules and full policy ID under
   * the owner's data key wherever passwords are written as Seal v2; {@code plain} writes them back into the plain
   * columns, the documented way back to an earlier release (§7).
   */
  private MetadataMode metadata = MetadataMode.SEALED;
  private final SealMigration sealMigration = new SealMigration();
  private final MetadataMigration metadataMigration = new MetadataMigration();
  private final RecentlyDeleted recentlyDeleted = new RecentlyDeleted();

  private final Anchor anchor = new Anchor();

  /** Item AAD floors (ADR-0025 §1). {@code v1} accepts every row Manager can open. */
  public enum AadFloor {
    V1, V2
  }

  /** How item metadata is stored (ADR-0035). */
  public enum MetadataMode {
    SEALED, PLAIN
  }

  /** Seal formats Manager can write or require. */
  public enum SealWriteFormat {
    V1, V2
  }

  public String getKeyHex() {
    return keyHex;
  }

  public void setKeyHex(String keyHex) {
    this.keyHex = keyHex;
  }

  public String getKeyId() {
    return keyId;
  }

  public void setKeyId(String keyId) {
    this.keyId = keyId;
  }

  public SealWriteFormat getSealFormat() {
    return sealFormat;
  }

  public void setSealFormat(SealWriteFormat sealFormat) {
    this.sealFormat = sealFormat;
  }

  public SealWriteFormat getSealFloor() {
    return sealFloor;
  }

  public void setSealFloor(SealWriteFormat sealFloor) {
    this.sealFloor = sealFloor;
  }

  public boolean isAutomaticFloors() {
    return automaticFloors;
  }

  public void setAutomaticFloors(boolean automaticFloors) {
    this.automaticFloors = automaticFloors;
  }

  public AadFloor getAadFloor() {
    return aadFloor;
  }

  public void setAadFloor(AadFloor aadFloor) {
    this.aadFloor = aadFloor;
  }

  public MetadataMode getMetadata() {
    return metadata;
  }

  public void setMetadata(MetadataMode metadata) {
    this.metadata = metadata;
  }

  public MetadataMigration getMetadataMigration() {
    return metadataMigration;
  }

  public RecentlyDeleted getRecentlyDeleted() {
    return recentlyDeleted;
  }

  public SealMigration getSealMigration() {
    return sealMigration;
  }

  public Anchor getAnchor() {
    return anchor;
  }

  /**
   * The rollback anchor (ADR-0025 §2), on by default. It follows the keyring (D21): with the keyring off it is off too,
   * and setting {@code enabled=true} explicitly then refuses startup. {@code enabled=false} turns it off.
   */
  public static class Anchor {
    /** Unset or blank means the default: on whenever the keyring is on. */
    private Boolean enabled;

    public Boolean getEnabled() {
      return enabled;
    }

    public void setEnabled(Boolean enabled) {
      this.enabled = enabled;
    }

    /**
     * The one-time code that confirms a re-anchor or the first anchor of an existing installation (ADR-0025 §4), as the
     * operator typed it. Unset or blank means none.
     */
    private String reanchor;

    /** Whether the anchor is wanted: unless the operator set {@code enabled=false}. The keyring decides the rest. */
    public boolean requested() {
      return !Boolean.FALSE.equals(enabled);
    }

    /** Whether the operator set {@code enabled=true}, which refuses startup while the keyring is off (D21). */
    public boolean explicit() {
      return Boolean.TRUE.equals(enabled);
    }

    public String getReanchor() {
      return reanchor;
    }

    public void setReanchor(String reanchor) {
      this.reanchor = reanchor;
    }

    /** The confirmation code, or {@code null} when none is set. */
    public String reanchorCode() {
      return reanchor == null || reanchor.isBlank() ? null : reanchor;
    }

    private final Compaction compaction = new Compaction();

    public Compaction getCompaction() {
      return compaction;
    }

    /** When logs are compacted (ADR-0025 §2): a schedule and a size threshold. Recording never waits for it. */
    public static class Compaction {
      /** {@code -} leaves compaction unscheduled. */
      public static final String DISABLED = "-";
      /** Nightly at 03:30, server time. */
      public static final String DEFAULT_CRON = "0 30 3 * * *";

      private String cron = DEFAULT_CRON;
      private long minRecords = 1000;

      public String getCron() {
        return cron;
      }

      public void setCron(String cron) {
        this.cron = cron;
      }

      /** A log is compacted once it holds at least this many records after its snapshot. */
      public long getMinRecords() {
        return minRecords;
      }

      public void setMinRecords(long minRecords) {
        this.minRecords = minRecords;
      }
    }
  }

  /** Operator-enabled bulk migration to Seal v2 with item AAD v2 (ADR-0024 §5, ADR-0025 §1). Off by default. */
  public static class SealMigration {
    private boolean enabled;
    private int batchSize = 100;
    private long intervalMillis = 5000;

    public boolean isEnabled() {
      return enabled;
    }

    public void setEnabled(boolean enabled) {
      this.enabled = enabled;
    }

    public int getBatchSize() {
      return batchSize;
    }

    public void setBatchSize(int batchSize) {
      this.batchSize = batchSize;
    }

    public long getIntervalMillis() {
      return intervalMillis;
    }

    public void setIntervalMillis(long intervalMillis) {
      this.intervalMillis = intervalMillis;
    }
  }

  public boolean isAllowDemoKey() {
    return allowDemoKey;
  }

  public void setAllowDemoKey(boolean allowDemoKey) {
    this.allowDemoKey = allowDemoKey;
  }

  /**
   * ADR-0035 §6: the background job that seals the metadata of existing items, or in the plain mode writes it back.
   * {@code enabled=false} only for tests that place rows by hand; it uses the Seal migration's batch size.
   */
  public static class MetadataMigration {
    private boolean enabled = true;
    private long intervalMillis = 5000;

    public boolean isEnabled() {
      return enabled;
    }

    public void setEnabled(boolean enabled) {
      this.enabled = enabled;
    }

    public long getIntervalMillis() {
      return intervalMillis;
    }

    public void setIntervalMillis(long intervalMillis) {
      this.intervalMillis = intervalMillis;
    }
  }

  /**
   * ADR-0036 §4: how long an item stays in Recently deleted before the purge job deletes it for good, 1 to 90 days, and
   * how often the job looks. There is no way to turn Recently deleted off.
   */
  public static class RecentlyDeleted {
    private int days = 30;
    private long purgeIntervalMillis = 3_600_000;

    public int getDays() {
      return days;
    }

    public void setDays(int days) {
      if (days < 1 || days > 90)
        throw new IllegalArgumentException("keynest.vault.recently-deleted.days must be from 1 to 90");
      this.days = days;
    }

    public long getPurgeIntervalMillis() {
      return purgeIntervalMillis;
    }

    public void setPurgeIntervalMillis(long purgeIntervalMillis) {
      if (purgeIntervalMillis < 1000)
        throw new IllegalArgumentException(
          "keynest.vault.recently-deleted.purge-interval-millis must be at least 1000");
      this.purgeIntervalMillis = purgeIntervalMillis;
    }
  }
}
