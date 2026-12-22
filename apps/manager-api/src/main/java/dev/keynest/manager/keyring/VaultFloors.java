package dev.keynest.manager.keyring;

import dev.keynest.manager.config.KeyringProperties;
import dev.keynest.manager.config.VaultKeyProperties;
import dev.keynest.manager.state.StateDirectory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.ArrayList;
import java.util.List;

/**
 * The floors in force: the Seal floor, the item AAD floor and the legacy key floor (ADR-0024 §5, ADR-0025 §1, ADR-0026
 * §4). Each is the higher of the operator's setting and what Manager raised by itself (ADR-0033 §5, T05).
 *
 * <p>
 * With the keyring on, every new item is written as Seal v2 under item AAD v2 with a per-user data key, so once no
 * stored row is below a floor, nothing Manager writes will be either. Manager then raises that floor itself, records it
 * in the state directory and logs it once; it never lowers one. The Seal and item AAD floors apply at once; the legacy
 * floor applies from the next start, which is when the environment key stops being read. With the keyring off there is
 * no state directory, so only the operator's settings count.
 */
public final class VaultFloors {

  private static final Logger LOG = LoggerFactory.getLogger(VaultFloors.class);
  private static final String SEAL_FLOOR_PENDING = "SELECT COUNT(*) FROM vault_items WHERE seal_version IS NULL "
    + "OR seal_version <> 2 OR aad_version IS NULL OR aad_version NOT IN (1, 2, 3)";
  private static final String AAD_FLOOR_PENDING = "SELECT COUNT(*) FROM vault_items WHERE aad_version IS NULL "
    + "OR aad_version NOT IN (2, 3)";
  /** ADR-0035 §6: rows whose metadata is not sealed yet. */
  private static final String METADATA_FLOOR_PENDING = "SELECT COUNT(*) FROM vault_items WHERE metadata_envelope IS NULL";

  private final StateDirectory directory;
  private final JdbcTemplate jdbc;
  private final boolean configuredSeal;
  private final boolean configuredAad;
  private final boolean legacyAtStart;
  private final boolean dataKeyWrites;
  private final boolean metadataSealing;
  private final Object raising = new Object();
  private volatile VaultFloorRecord recorded;
  private volatile boolean metadataRecorded;

  private VaultFloors(StateDirectory directory, JdbcTemplate jdbc, boolean configuredSeal, boolean configuredAad,
    boolean legacyAtStart, boolean dataKeyWrites, VaultFloorRecord recorded, boolean metadataSealing,
    boolean metadataRecorded) {
    this.dataKeyWrites = dataKeyWrites;
    this.metadataSealing = metadataSealing;
    this.metadataRecorded = metadataRecorded;
    this.directory = directory;
    this.jdbc = jdbc;
    this.configuredSeal = configuredSeal;
    this.configuredAad = configuredAad;
    this.legacyAtStart = legacyAtStart;
    this.recorded = recorded;
  }

  /** Only the operator's settings: the keyring is off, or automatic floors are switched off. */
  public static VaultFloors configured(VaultKeyProperties vault, KeyringProperties keyring) {
    return new VaultFloors(null, null, sealFloor(vault), aadFloor(vault),
      keyring.isEnabled() && keyring.legacyRefused(), false, VaultFloorRecord.NONE, false, false);
  }

  /**
   * ADR-0035 §7: the plain-again mode is the documented way back, so it is the one mode that lowers a floor. It removes
   * the metadata floor whether or not {@code keynest.vault.automatic-floors} is on, so a later start in the sealed mode
   * reads the rows written back plain and seals them again.
   */
  static void removeMetadataFloorIfPlain(KeyringRuntime runtime, VaultKeyProperties vault) {
    if (!runtime.enabled() || vault.getMetadata() != VaultKeyProperties.MetadataMode.PLAIN)
      return;
    StateDirectory directory = runtime.stateDirectory().orElseThrow();
    if (!VaultMetadataFloorRecord.read(directory))
      return;
    VaultMetadataFloorRecord.remove(directory);
    LOG.warn("keynest.vault.metadata=plain: the metadata floor recorded in {} was removed, so rows with plain "
      + "metadata are read again while every item is written back plain.", VaultMetadataFloorRecord.FILE);
  }

  /**
   * Reads the record and raises every floor that no stored row is below. Runs after the keyring opened, so
   * {@code runtime} knows whether new items use data keys and whether the legacy floor is in force for this start.
   */
  static VaultFloors automatic(KeyringRuntime runtime, VaultKeyProperties vault, JdbcTemplate jdbc) {
    StateDirectory directory = runtime.stateDirectory().orElseThrow();
    VaultFloorRecord record = VaultFloorRecord.read(directory);
    // A recorded floor with writes that would fall below it: the keyring went back to the legacy key (migration off
    // before any data key was used) with the v1 writer. Refused like the setting seal-floor=v2 with seal-format=v1.
    if (record.seal() && !runtime.dataKeyWrites() && vault.getSealFormat() != VaultKeyProperties.SealWriteFormat.V2)
      throw new IllegalStateException("the Seal floor Manager raised (recorded in " + VaultFloorRecord.FILE + " in the "
        + "state directory) requires keynest.vault.seal-format=v2 while new items use the legacy key; set it, or turn "
        + "the keyring migration back on");
    boolean metadataSealing = vault.getMetadata() == VaultKeyProperties.MetadataMode.SEALED;
    removeMetadataFloorIfPlain(runtime, vault);
    boolean metadataRecorded = VaultMetadataFloorRecord.read(directory);
    var floors = new VaultFloors(directory, jdbc, sealFloor(vault), aadFloor(vault), runtime.legacyRefused(),
      runtime.dataKeyWrites(), record, metadataSealing, metadataRecorded);
    floors.raiseIfReady();
    return floors;
  }

  private static boolean sealFloor(VaultKeyProperties vault) {
    return vault.getSealFloor() == VaultKeyProperties.SealWriteFormat.V2;
  }

  private static boolean aadFloor(VaultKeyProperties vault) {
    return vault.getAadFloor() == VaultKeyProperties.AadFloor.V2;
  }

  /** Whether Seal v1 envelopes are refused on every read. */
  public boolean sealV2() {
    return configuredSeal || recorded.seal();
  }

  /** Whether rows below item AAD v2 are refused on every read. */
  public boolean aadV2() {
    return configuredAad || recorded.aad();
  }

  /** Whether rows with plain metadata are refused on every read (ADR-0035 §6). */
  public boolean metadataSealed() {
    return metadataRecorded;
  }

  /** Whether the legacy key is refused in this run (decided at startup). */
  public boolean legacyRefused() {
    return legacyAtStart;
  }

  /** Whether the Seal floor in force came from the record rather than from the operator's setting. */
  public boolean sealRaisedAutomatically() {
    return recorded.seal() && !configuredSeal;
  }

  /** Whether the item AAD floor in force came from the record rather than from the operator's setting. */
  public boolean aadRaisedAutomatically() {
    return recorded.aad() && !configuredAad;
  }

  /**
   * Raises, records and logs every floor that no stored row is below. Called at startup and when a migration pass
   * reports nothing left. Only with the keyring on, where every new item uses a data key; a no-op otherwise.
   */
  public void raiseIfReady() {
    if (directory == null || !dataKeyWrites)
      return;
    synchronized (raising) {
      raise();
    }
  }

  private void raise() {
    VaultFloorRecord current = recorded;
    boolean seal = current.seal() || count(SEAL_FLOOR_PENDING) == 0;
    boolean aad = seal && (current.aad() || count(AAD_FLOOR_PENDING) == 0);
    boolean legacy = seal && (current.legacy() || VaultEnvelopeInventory.read(jdbc).legacyEnvelopes() == 0);
    VaultFloorRecord next = current.with(new VaultFloorRecord(seal, aad, legacy));
    if (next.equals(current))
      return;
    next.write(directory);
    recorded = next;
    List<String> raised = new ArrayList<>();
    if (next.seal() && !current.seal())
      raised.add("Seal v1 envelopes are refused (seal floor v2)");
    if (next.aad() && !current.aad())
      raised.add("rows below item AAD v2 are refused (item AAD floor v2)");
    if (next.legacy() && !current.legacy())
      raised.add(
        "the legacy key is refused from the next start (legacy floor), so KEYNEST_VAULT_KEY_HEX is then not " + "read");
    LOG.info(
      "No stored vault item is below a raised floor, so Manager raised it and recorded it in {}: {}. Floors are "
        + "never lowered automatically; see docs/operators/seal-format.md.",
      VaultFloorRecord.FILE, String.join("; ", raised));
  }

  /**
   * ADR-0035 §6: once no row has plain metadata, rows with plain metadata are refused. Called by the metadata job when a
   * pass leaves nothing pending, so the job has run at least once; never in the plain mode, and only with the keyring on.
   */
  public void raiseMetadataIfReady() {
    if (directory == null || !dataKeyWrites)
      return;
    synchronized (raising) {
      raiseMetadata();
    }
  }

  private void raiseMetadata() {
    if (!metadataSealing || metadataRecorded || count(METADATA_FLOOR_PENDING) != 0)
      return;
    VaultMetadataFloorRecord.write(directory);
    metadataRecorded = true;
    LOG.info(
      "Every stored vault item's metadata is sealed, so Manager raised the metadata floor and recorded it in {}: "
        + "rows with plain metadata are refused. See docs/operators/metadata-sealing.md.",
      VaultMetadataFloorRecord.FILE);
  }

  private long count(String sql) {
    Long count = jdbc.queryForObject(sql, Long.class);
    return count == null ? 0 : count;
  }
}
