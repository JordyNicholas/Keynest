package dev.keynest.manager.vault;

import dev.keynest.manager.config.VaultKeyProperties;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.stereotype.Component;

/**
 * Refuses startup with {@code keynest.vault.seal-floor=v2} while any row is not yet Seal v2 on item AAD (ADR-0024 §5),
 * and with {@code keynest.vault.aad-floor=v2} while any row is below item AAD v2 (ADR-0025 §1). Runs during context
 * refresh, before the web server accepts requests. Both floors are also enforced on every read, so a database writer who
 * edits {@code seal_version} or {@code aad_version} cannot make an older envelope open.
 */
@Component
class VaultSealFloorGuard implements InitializingBean {
  private final VaultItemRepository items;
  private final VaultKeyProperties properties;

  VaultSealFloorGuard(VaultItemRepository items, VaultKeyProperties properties) {
    this.items = items;
    this.properties = properties;
  }

  @Override
  public void afterPropertiesSet() {
    if (properties.getSealFloor() != VaultKeyProperties.SealWriteFormat.V2)
      return;
    long pending = items.countSealFloorPending();
    if (pending > 0)
      throw new IllegalStateException("keynest.vault.seal-floor=v2 refused: " + pending
        + " vault items still need the Seal v2 migration; run it with keynest.vault.seal-migration.enabled=true first");
    if (properties.getAadFloor() != VaultKeyProperties.AadFloor.V2)
      return;
    long belowAad = items.countAadFloorPending();
    if (belowAad > 0)
      throw new IllegalStateException("keynest.vault.aad-floor=v2 refused: " + belowAad
        + " vault items are still below item AAD v2; run the migration with keynest.vault.seal-migration.enabled=true "
        + "first");
  }
}
