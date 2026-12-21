package dev.keynest.manager.vault;

import dev.keynest.manager.keyring.VaultFloors;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.stereotype.Component;

/**
 * Refuses startup with the Seal floor raised while any row is not yet Seal v2 on item AAD (ADR-0024 §5), and with the
 * item AAD floor raised while any row is below item AAD v2 (ADR-0025 §1). A floor is raised by the operator's setting
 * or by Manager itself, recorded in the state directory (ADR-0033 §5, T05). Runs during context refresh, before the web
 * server accepts requests. Both floors are also enforced on every read, so a database writer who edits
 * {@code seal_version} or {@code aad_version} cannot make an older envelope open.
 */
@Component
class VaultSealFloorGuard implements InitializingBean {
  private static final String RECORDED = "; the floor was raised by Manager and recorded in vault-floors in the state "
    + "directory, so the database holds rows from before the migration. If it was restored on purpose, start with "
    + "keynest.vault.automatic-floors=false and run the migration again; see Floors in docs/operators/seal-format.md";
  private final VaultItemRepository items;
  private final VaultFloors floors;

  VaultSealFloorGuard(VaultItemRepository items, VaultFloors floors) {
    this.items = items;
    this.floors = floors;
  }

  @Override
  public void afterPropertiesSet() {
    if (!floors.sealV2())
      return;
    long pending = items.countSealFloorPending();
    if (pending > 0)
      throw new IllegalStateException(
        (floors.sealRaisedAutomatically() ? "the Seal floor" : "keynest.vault.seal-floor=v2") + " refused: " + pending
          + " vault items still need the Seal v2 migration; run it with keynest.vault.seal-migration.enabled=true first"
          + (floors.sealRaisedAutomatically() ? RECORDED : ""));
    if (!floors.aadV2())
      return;
    long belowAad = items.countAadFloorPending();
    if (belowAad > 0)
      throw new IllegalStateException((floors.aadRaisedAutomatically()
        ? "the item AAD floor"
        : "keynest.vault.aad-floor=v2") + " refused: " + belowAad
        + " vault items are still below item AAD v2; run the migration with keynest.vault.seal-migration.enabled=true "
        + "first" + (floors.aadRaisedAutomatically() ? RECORDED : ""));
  }
}
