package dev.keynest.manager.vault;

/**
 * A vault item differs from its owner's rollback anchor (ADR-0025), so the read, or the write that read it, is refused
 * until the operator acts. The message is fixed and names no item, user or kind; the security event names the item and
 * the kind.
 */
public final class VaultItemUnavailable extends RuntimeException {

  static final String MESSAGE = "vault item unavailable: it differs from the rollback anchor";

  VaultItemUnavailable() {
    super(MESSAGE);
  }
}
