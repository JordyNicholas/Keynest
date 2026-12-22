package dev.keynest.manager.vault;

import java.time.Clock;
import org.springframework.stereotype.Component;

/** Test access to one run of the Recently deleted purge (ADR-0036 §4) at a chosen time. */
@Component
public class VaultRecentlyDeletedPurgeAccess {
  private final VaultRecentlyDeletedPurge purge;

  VaultRecentlyDeletedPurgeAccess(VaultRecentlyDeletedPurge purge) {
    this.purge = purge;
  }

  public int run(Clock at) {
    return purge.run(at);
  }
}
