package dev.keynest.manager.vault;

import jakarta.persistence.PostLoad;
import jakarta.persistence.PostPersist;
import jakarta.persistence.PostRemove;
import jakarta.persistence.PostUpdate;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreRemove;
import dev.keynest.manager.instance.InstallationClaim;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * Connects every write of a {@link VaultItem} to the rollback anchor (ADR-0025 §2), whichever service makes it: create,
 * update, delete, native restore and the seal and data key reseals all change items through the entity.
 *
 * <p>
 * Loading, persisting or removing an item in a read-write transaction enlists the transaction with the anchor before any
 * flush, so the anchor's step 1 runs before the commit. Each insert, update and delete the flush writes is then handed
 * to the anchor. A change in a transaction the anchor did not enlist, or after its step 1, is refused. Every load is also
 * checked against the anchor, which refuses an item that differs from it.
 *
 * <p>
 * Hibernate creates this listener through Spring. The anchor is looked up when an event arrives, because the anchor
 * needs the keyring, which needs the transaction manager, which needs this listener. Every application context has the
 * anchor; a test slice without it has nothing to record, as with the anchor off.
 */
@Component
public class VaultItemAnchorListener {

  private final ObjectProvider<VaultAnchor> anchor;
  private final ObjectProvider<InstallationClaim> claim;

  public VaultItemAnchorListener(ObjectProvider<VaultAnchor> anchor, ObjectProvider<InstallationClaim> claim) {
    this.anchor = anchor;
    this.claim = claim;
  }

  /** Enlists a read-write transaction, then checks the loaded item against its owner's anchor (ADR-0025). */
  @PostLoad
  void loaded(VaultItem item) {
    // ADR-0027 §8: a read-write transaction that may change items checks the installation claim before its commit.
    claim.ifAvailable(InstallationClaim::enlistWrite);
    anchor.ifAvailable(found -> found.loaded(item));
  }

  @PrePersist
  @PreRemove
  void enlist(VaultItem item) {
    claim.ifAvailable(InstallationClaim::enlistWrite);
    anchor.ifAvailable(VaultAnchor::enlist);
  }

  @PostPersist
  @PostUpdate
  void written(VaultItem item) {
    anchor.ifAvailable(found -> found.written(item));
  }

  @PostRemove
  void removed(VaultItem item) {
    anchor.ifAvailable(found -> found.removed(item));
  }
}
