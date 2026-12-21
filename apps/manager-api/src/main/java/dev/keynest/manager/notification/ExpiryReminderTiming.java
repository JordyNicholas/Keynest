package dev.keynest.manager.notification;

import dev.keynest.policy.kind.CredentialKind;
import dev.keynest.policy.schema.PolicyRegistry;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/** Applies the same effective-expiry and notice-window rules for scanning and dispatch. */
@Component
class ExpiryReminderTiming {
  private final PolicyRegistry policies;

  @Autowired
  ExpiryReminderTiming(PolicyRegistry policies) {
    this.policies = policies;
  }

  /** The expiry with no account rules to fall back on: only registered policies give a window. */
  Instant effectiveExpiry(OffsetDateTime explicitExpiry, OffsetDateTime lastRotatedAt, OffsetDateTime createdAt,
    String policyId) {
    return effectiveExpiry(explicitExpiry, lastRotatedAt, createdAt, policyId, () -> null);
  }

  /**
   * The item's own expiry date if it has one; otherwise the date its password was set plus a window. The window is
   * the registered policy's when the policy ID names one. ADR-0033 §5, T26: an ID that names none (site rules, an
   * item's own rules, or account rules since changed) takes the owner's current account window, the one the account
   * rules give an item saved under them, since those rules carried that window. A credential kind's ID never does: its
   * kind has its own rules.
   */
  Instant effectiveExpiry(OffsetDateTime explicitExpiry, OffsetDateTime lastRotatedAt, OffsetDateTime createdAt,
    String policyId, Supplier<Integer> accountMaxAgeDays) {
    if (explicitExpiry != null) {
      return explicitExpiry.toInstant();
    }
    if (policyId == null) {
      return null;
    }
    var registered = policies.find(policyId);
    Integer maxAge;
    if (registered.isPresent())
      maxAge = registered.get().toRuntimePolicy().maxAgeDays();
    else if (policyId.startsWith(CredentialKind.RESERVED_PREFIX))
      maxAge = null;
    else
      maxAge = accountMaxAgeDays.get();
    if (maxAge == null) {
      return null;
    }
    OffsetDateTime passwordSetAt = lastRotatedAt == null ? createdAt : lastRotatedAt;
    return passwordSetAt.toInstant().plus(maxAge, ChronoUnit.DAYS);
  }

  boolean isDue(Instant expiry, Integer noticeDays, Instant now) {
    int leadDays = noticeDays == null ? 0 : Math.max(0, noticeDays);
    return expiry != null && !expiry.isAfter(now.plus(leadDays, ChronoUnit.DAYS));
  }
}
