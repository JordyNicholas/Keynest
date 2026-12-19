package dev.keynest.manager.policy;

import dev.keynest.policy.PasswordPolicy;
import dev.keynest.policy.PasswordValidator;
import dev.keynest.policy.ValidationResult;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.springframework.stereotype.Component;

/**
 * The Manager's password check: the policy library's checks, plus the operator's common passwords for the
 * length-and-blocklist preset (ADR-0030 §5). Every place the Manager checks a password goes through here, so the
 * check tool, Vault saves, generation and the health report give the same answer.
 */
@Component
public final class PasswordChecks {
  /** The violation code for a password on the operator's list. */
  public static final String COMMON_PASSWORD = "password.common";
  static final String LENGTH_BLOCKLIST_ID = "keynest.length-blocklist.v1";

  private final CommonPasswords common;

  public PasswordChecks(CommonPasswords common) {
    this.common = Objects.requireNonNull(common, "common");
  }

  /** Checks without the operator's list, for callers that run without it. */
  public static PasswordChecks libraryOnly() {
    return new PasswordChecks(CommonPasswords.none());
  }

  /** Checks {@code password} against {@code policy}; {@code username} may be {@code null}. */
  public ValidationResult validate(String password, PasswordPolicy policy, String username) {
    return validate(password, policy, username, policy);
  }

  /**
   * Checks {@code password} against {@code policy}, the rules an item resolved to. The operator's list applies when
   * either those rules or the account's own rules are the preset: a website's rules replace the account's where they
   * disagree, and no website's rules say anything about common passwords, so the account's list still holds for its
   * items (ADR-0030 §3, as with blocked strings).
   */
  public ValidationResult validate(String password, PasswordPolicy policy, String username,
    PasswordPolicy accountPolicy) {
    ValidationResult result = PasswordValidator.validate(password, policy, username);
    if (!(appliesTo(policy) || appliesTo(accountPolicy)) || !common.contains(password))
      return result;
    List<String> violations = new ArrayList<>(result.violations());
    violations.add(COMMON_PASSWORD);
    return ValidationResult.failed(violations);
  }

  /** Whether {@code policy} is the length-and-blocklist preset, the only rules that use the operator's list. */
  static boolean appliesTo(PasswordPolicy policy) {
    if (policy == null)
      return false;
    String id = policy.id();
    return LENGTH_BLOCKLIST_ID.equals(id)
      || AccountPasswordPolicyService.MODE_LENGTH_BLOCKLIST.equals(AccountPasswordPolicyService.modeOf(id));
  }
}
