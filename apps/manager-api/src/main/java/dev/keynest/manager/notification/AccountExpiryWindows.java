package dev.keynest.manager.notification;

import dev.keynest.manager.policy.AccountPasswordPolicyService;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/**
 * ADR-0033 §5, T26: the expiry window of an owner's account rules as they stand now, for items whose own policy ID names
 * no registered policy (site rules, an item's own rules, or account rules the owner has since changed).
 */
@Component
class AccountExpiryWindows {
  private final AccountPasswordPolicyService policies;

  AccountExpiryWindows(AccountPasswordPolicyService policies) {
    this.policies = policies;
  }

  /** The owner's account window in days, or {@code null} when the rules have none or the account is gone. */
  Integer maxAgeDays(UUID ownerId) {
    try {
      return policies.effectiveForRead(ownerId).maxAgeDays();
    } catch (ResponseStatusException gone) {
      return null;
    }
  }
}
