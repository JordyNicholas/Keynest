package dev.keynest.manager.vault;

import dev.keynest.manager.config.VaultKeyProperties;
import dev.keynest.manager.keyring.VaultFloors;
import dev.keynest.manager.keyring.VaultKeys;
import dev.keynest.seal.KeynestSeal;
import dev.keynest.seal.SealFormat;

import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.EnumSet;
import java.util.Objects;
import java.util.UUID;

/**
 * Seals and opens an item's metadata (ADR-0035 §1): a Seal v2 envelope under the same key as the item's password, with
 * the metadata AAD that binds the owner, the item and the generation.
 *
 * <p>
 * Metadata is sealed on every write, under the key the password uses (a per-user data key, or the environment key when
 * the keyring is off), unless {@code keynest.vault.metadata=plain}. The metadata envelope is always Seal v2; the
 * password keeps the Seal format the installation writes. A sealed row is on item AAD v3, whose plain {@code policy_id}
 * is the family of the full ID in the metadata (§3).
 */
@Component
public class VaultMetadataSeal {

  private final KeynestSeal seal;
  private final VaultKeys keys;
  private final VaultFloors floors;
  private final boolean sealed;

  public VaultMetadataSeal(KeynestSeal seal, VaultKeys keys, VaultFloors floors, VaultKeyProperties properties) {
    this.seal = seal;
    this.keys = keys;
    this.floors = floors;
    this.sealed = properties.getMetadata() == VaultKeyProperties.MetadataMode.SEALED;
  }

  /** Whether new writes seal metadata, rather than the plain-again mode of ADR-0035 §7. */
  public boolean sealsMetadata() {
    return sealed;
  }

  /**
   * Whether a write seals the metadata: always in the sealed mode, with a data key or with the environment key, and
   * whatever Seal format the password is written in. The metadata itself is always Seal v2.
   */
  boolean sealsWith(VaultKeys.WriteKey key, boolean sealV2) {
    return sealed;
  }

  /** Seals {@code details} for {@code generation}, always as Seal v2, under the key the password uses. */
  byte[] seal(VaultKeys.WriteKey key, UUID owner, UUID itemId, long generation, VaultItemMetadata details) {
    byte[] plaintext = details.toJson();
    try {
      return key.seal(seal, plaintext, VaultItemAad.metadataV1(owner, itemId, generation), true);
    } finally {
      Arrays.fill(plaintext, (byte) 0);
    }
  }

  /** Opens a loaded item's metadata, or marks it unreadable; never throws for a refused row. */
  void open(VaultItem item) {
    try {
      VaultItemMetadata opened = open(item.getUserId(), item.getId(), item.getGeneration(), item.getMetadataEnvelope(),
        item.storedPolicyId(), item.getAadVersion(), item.plainLabel(), item.plainUrl(), item.plainUsername(),
        item.plainItemRules());
      if (item.getMetadataEnvelope() == null)
        item.metadataFromPlainColumns();
      else
        item.metadataOpened(opened);
    } catch (VaultItemMetadataUnreadable refused) {
      item.metadataRefused();
    }
  }

  /**
   * The details of one stored row: opened from {@code envelope}, or the plain columns when the row has none.
   *
   * @throws VaultItemMetadataUnreadable when the envelope does not open, does not agree with the row's policy family and
   *                                     AAD version, or when the metadata floor refuses a plain row
   */
  VaultItemMetadata open(UUID owner, UUID itemId, long generation, byte[] envelope, String storedPolicyId,
    Integer aadVersion, String label, String url, String username, String itemRules) {
    if (envelope == null) {
      // A plain row on item AAD v3 never comes from Manager: its password AAD names a family, not a full ID.
      if (floors.metadataSealed() || Objects.equals(aadVersion, VaultItemAad.VERSION_ITEM_V3) || storedPolicyId == null)
        throw new VaultItemMetadataUnreadable();
      return new VaultItemMetadata(label, url, username, itemRules, storedPolicyId);
    }
    // A sealed row keeps no detail in the clear: one there was written by something other than Manager.
    if (!Objects.equals(aadVersion, VaultItemAad.VERSION_ITEM_V3) || generation < 1 || label != null || url != null
      || username != null || itemRules != null)
      throw new VaultItemMetadataUnreadable();
    VaultItemMetadata opened;
    try {
      byte[] key = keys.forRead(owner, envelope);
      byte[] plaintext = null;
      try {
        plaintext = seal.open(envelope, key, VaultItemAad.metadataV1(owner, itemId, generation),
          EnumSet.of(SealFormat.V2));
        opened = VaultItemMetadata.fromJson(plaintext);
      } finally {
        Arrays.fill(key, (byte) 0);
        if (plaintext != null)
          Arrays.fill(plaintext, (byte) 0);
      }
    } catch (RuntimeException failure) {
      // An envelope that fails, a key that cannot be used or a document this release did not write. No detail is kept.
      throw new VaultItemMetadataUnreadable();
    }
    // §3: the plain family must be the full ID's, so the plain-column readers (the kind check, the reminder timing)
    // read what the sealed metadata holds.
    if (!PolicyFamilies.of(opened.policyId()).equals(storedPolicyId))
      throw new VaultItemMetadataUnreadable();
    return opened;
  }
}
