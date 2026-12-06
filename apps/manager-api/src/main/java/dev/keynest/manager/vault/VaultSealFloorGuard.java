package dev.keynest.manager.vault;

import dev.keynest.manager.config.VaultKeyProperties;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.stereotype.Component;

/**
 * Refuses startup with {@code keynest.vault.seal-floor=v2} while any row still needs the Seal v2 migration (ADR-0024
 * §5). Runs during context refresh, before the web server accepts requests. The floor itself is enforced on every read,
 * so a database writer who edits {@code seal_version} cannot make a v1 envelope open.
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
    long pending = items.countSealMigrationPending();
    if (pending > 0)
      throw new IllegalStateException("keynest.vault.seal-floor=v2 refused: " + pending
        + " vault items still need the Seal v2 migration; run it with keynest.vault.seal-migration.enabled=true first");
  }
}
