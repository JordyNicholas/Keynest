package dev.keynest.manager.vault;

import dev.keynest.policy.kind.CredentialKind;

/** Reads a stored kind and checks it against the row's policy ID (ADR-0031 §2). */
final class VaultItemKinds {

  private VaultItemKinds() {
  }

  /** Whether the row's kind is known and agrees with its policy ID. */
  static boolean agrees(VaultItem item) {
    try {
      return CredentialKind.fromWire(item.getKind()).agreesWith(item.getPolicyId());
    } catch (IllegalArgumentException | NullPointerException unknown) {
      return false;
    }
  }

  /**
   * The row's kind, once it agrees with the policy ID.
   *
   * @throws VaultItemKindMismatch when the kind is unknown or disagrees with the policy ID
   */
  static CredentialKind require(VaultItem item) {
    if (!agrees(item))
      throw new VaultItemKindMismatch();
    return CredentialKind.fromWire(item.getKind());
  }
}
