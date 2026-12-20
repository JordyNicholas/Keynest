package dev.keynest.manager.vault;

import dev.keynest.manager.policy.ItemRulesText;
import dev.keynest.policy.rules.PasswordRulesParser;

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

  /**
   * The item's own rules in force when they still parse, for a backup: a string a later, stricter parser refuses is left
   * out, so the row restores as unavailable instead of making the file unreadable.
   */
  static String forBackup(VaultItem item) {
    String rules = active(item);
    if (rules == null)
      return null;
    try {
      PasswordRulesParser.parse(rules);
      return rules;
    } catch (IllegalArgumentException unreadable) {
      return null;
    }
  }

  /** Whether the policy ID names the item's own rules but the stored string is missing or does not match it. */
  static boolean unavailable(VaultItem item) {
    return ItemRulesText.isItemRulesId(item.getPolicyId()) && active(item) == null;
  }
}
