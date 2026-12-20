package dev.keynest.manager.policy;

import dev.keynest.policy.rules.PasswordRulesParser;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * Password rules for one Vault item, confirmed by the owner (ADR-0032 §4, §5): a Password Rules string read from the
 * page by the browser companion or typed by the owner. The item's policy ID names the first 128 bits of the string's
 * SHA-256, and the item AAD binds the policy ID, so the stored string is authenticated by every reveal: a string that
 * no longer matches its policy ID is not used.
 */
public final class ItemRulesText {
  /** The policy ID prefix of an item under its own rules. */
  public static final String POLICY_PREFIX = "keynest.page.";
  /** The longest rules string, the parser's own limit. */
  public static final int MAX_LENGTH = PasswordRulesParser.MAX_INPUT_LENGTH;
  private static final int DIGEST_HEX = 32;

  private ItemRulesText() {
  }

  /**
   * The string as stored: trimmed, or {@code null} when blank.
   *
   * @throws IllegalArgumentException with a violation code when it is too long or holds anything but printable ASCII
   */
  public static String normalize(String raw) {
    if (raw == null || raw.isBlank())
      return null;
    String rules = raw.strip();
    if (rules.length() > MAX_LENGTH)
      throw new IllegalArgumentException("rules.too_long");
    for (int i = 0; i < rules.length(); i++) {
      char c = rules.charAt(i);
      if (c < 0x20 || c > 0x7e)
        throw new IllegalArgumentException("item_rules.not_ascii");
    }
    return rules;
  }

  /** The policy ID of an item under these rules. */
  public static String policyId(String rules) {
    try {
      byte[] digest = MessageDigest.getInstance("SHA-256").digest(rules.getBytes(StandardCharsets.US_ASCII));
      return POLICY_PREFIX + HexFormat.of().formatHex(digest).substring(0, DIGEST_HEX);
    } catch (NoSuchAlgorithmException unavailable) {
      throw new IllegalStateException("SHA-256 unavailable", unavailable);
    }
  }

  /** Whether a policy ID names an item's own rules. */
  public static boolean isItemRulesId(String policyId) {
    return policyId != null && policyId.startsWith(POLICY_PREFIX);
  }

  /** Whether a stored string is the one its row's policy ID names. */
  public static boolean matches(String policyId, String rules) {
    return isItemRulesId(policyId) && rules != null && MessageDigest
      .isEqual(policyId.getBytes(StandardCharsets.US_ASCII), policyId(rules).getBytes(StandardCharsets.US_ASCII));
  }
}
