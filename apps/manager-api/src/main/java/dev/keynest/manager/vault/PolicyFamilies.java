package dev.keynest.manager.vault;

import dev.keynest.policy.PasswordPolicy;
import dev.keynest.policy.kind.CredentialKind;

import java.util.Objects;
import java.util.Set;

/**
 * The plain family a sealed item keeps of its policy ID (ADR-0035 §3), so the database no longer names a site's domain,
 * an account ID or a hash of the item's own rules. The full ID is in the sealed metadata.
 *
 * <p>
 * The mapping is fixed: it reads only the ID's own text, never a registry, so an ID maps to the same family in every
 * release. Item AAD v3 binds the family, so a change here would make sealed passwords unreadable. A family maps to
 * itself.
 */
final class PolicyFamilies {

  static final String SITE = "keynest.site";
  static final String ACCOUNT = "keynest.account";
  static final String PAGE = "keynest.page";
  static final String OTHER = "keynest.other";

  /** The built-in IDs that stay as they are. A kind ID ({@code keynest.kind.…}) stays as it is too. */
  private static final Set<String> BUILT_IN = Set.of(PasswordPolicy.DEFAULT_POLICY_ID, "keynest.length-blocklist.v1");

  private PolicyFamilies() {
  }

  /** The family stored in the plain column for {@code policyId}. */
  static String of(String policyId) {
    Objects.requireNonNull(policyId, "policyId");
    if (BUILT_IN.contains(policyId) || policyId.startsWith(CredentialKind.RESERVED_PREFIX))
      return policyId;
    if (named(policyId, SITE))
      return SITE;
    if (named(policyId, ACCOUNT) || policyId.startsWith("keynest.length-blocklist.v1."))
      return ACCOUNT;
    if (named(policyId, PAGE))
      return PAGE;
    return OTHER;
  }

  private static boolean named(String policyId, String family) {
    return policyId.equals(family) || policyId.startsWith(family + ".");
  }
}
