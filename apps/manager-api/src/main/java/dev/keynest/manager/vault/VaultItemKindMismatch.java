package dev.keynest.manager.vault;

/**
 * A vault item's stored kind and policy ID disagree (ADR-0031 §2), so it is never opened under either kind. Only a
 * database writer can make a row like this: the API always writes the two together. The message is fixed and names no
 * item, user or kind.
 */
public final class VaultItemKindMismatch extends RuntimeException {

  static final String MESSAGE = "vault item unavailable: its kind and policy do not agree";

  VaultItemKindMismatch() {
    super(MESSAGE);
  }
}
