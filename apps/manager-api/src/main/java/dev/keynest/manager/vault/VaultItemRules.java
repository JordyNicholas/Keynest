package dev.keynest.manager.vault;

import dev.keynest.manager.policy.ItemRulesText;

/**
 * Reads an item's own rules (ADR-0032 §5). The stored string counts only while the row's policy ID names its digest;
 * the policy ID is in the item AAD, so a database writer who edits the string cannot make it apply.
 */
final class VaultItemRules {

  private VaultItemRules() {
  }

  /** The item's own rules in force, or {@code null}. */
  static String active(VaultItem item) {
    return ItemRulesText.matches(item.getPolicyId(), item.getItemRules()) ? item.getItemRules() : null;
  }

  /** Whether the policy ID names the item's own rules but the stored string is missing or does not match it. */
  static boolean unavailable(VaultItem item) {
    return ItemRulesText.isItemRulesId(item.getPolicyId()) && active(item) == null;
  }
}
