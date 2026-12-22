package dev.keynest.manager.vault;

import jakarta.persistence.PostLoad;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * Opens each loaded item's sealed metadata (ADR-0035 §1), after the rollback anchor's check, and refuses a write that
 * would leave a sealed row's metadata on another generation than its password, or put a detail beside it in the clear.
 *
 * <p>
 * Hibernate creates this listener through Spring; the sealing service is looked up when an event arrives, as the anchor
 * listener does. A test slice without it leaves the details unopened, and reading one then fails.
 */
@Component
public class VaultItemMetadataListener {

  private final ObjectProvider<VaultMetadataSeal> seal;

  public VaultItemMetadataListener(ObjectProvider<VaultMetadataSeal> seal) {
    this.seal = seal;
  }

  @PostLoad
  void loaded(VaultItem item) {
    seal.ifAvailable(found -> found.open(item));
  }

  /**
   * A row with sealed metadata must hold it for its own generation, and no detail in the plain columns. A flush in the
   * middle of an edit passes: the edit's details wait in memory until the write seals them with the next password.
   */
  @PrePersist
  @PreUpdate
  void writing(VaultItem item) {
    if (item.getMetadataEnvelope() == null)
      return;
    if (item.getMetadataGeneration() != item.getGeneration())
      throw new IllegalStateException(
        "vault item password changed without its metadata sealed for the same generation");
    if (item.plainLabel() != null || item.plainUrl() != null || item.plainUsername() != null
      || item.plainItemRules() != null)
      throw new IllegalStateException("vault item has both sealed and plain details");
  }
}
