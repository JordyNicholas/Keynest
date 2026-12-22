package dev.keynest.manager.vault;

import dev.keynest.policy.kind.CredentialKind;

/** Reads a stored kind and checks it against the row's policy ID (ADR-0031 §2). */
final class VaultItemKinds {

  private VaultItemKinds() {
  }

  /** Whether the row's kind is known and agrees with its policy ID; never for a row whose details cannot be read. */
  static boolean agrees(VaultItem item) {
    return !item.isMetadataUnreadable() && agrees(item.getKind(), item.getPolicyId());
  }

  /** Whether a stored kind is known and agrees with the stored policy ID. */
  static boolean agrees(String kind, String policyId) {
    if (kind == null)
      return false;
    try {
      return CredentialKind.fromWire(kind).agreesWith(policyId);
    } catch (IllegalArgumentException unknown) {
      return false;
    }
  }

  /**
   * The row's kind, once it agrees with the policy ID.
   *
   * @throws VaultItemKindMismatch        when the kind is unknown or disagrees with the policy ID
   * @throws VaultItemMetadataUnreadable when the row's details cannot be read (ADR-0035)
   */
  static CredentialKind require(VaultItem item) {
    if (item.isMetadataUnreadable())
      throw new VaultItemMetadataUnreadable();
    if (!agrees(item))
      throw new VaultItemKindMismatch();
    return CredentialKind.fromWire(item.getKind());
  }
}
