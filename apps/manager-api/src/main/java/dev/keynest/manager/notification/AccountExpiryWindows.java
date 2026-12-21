package dev.keynest.manager.notification;

import dev.keynest.manager.policy.AccountPasswordPolicyService;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/**
 * ADR-0033 §5, T26: the expiry window of an owner's account rules as they stand now, for items whose own policy ID names
 * no registered policy (site rules, an item's own rules, or account rules the owner has since changed).
 */
@Component
class AccountExpiryWindows {
  private static final Logger LOG = LoggerFactory.getLogger(AccountExpiryWindows.class);

  private final AccountPasswordPolicyService policies;

  AccountExpiryWindows(AccountPasswordPolicyService policies) {
    this.policies = policies;
  }

  /**
   * The owner's account window in days, or {@code null} when the rules have none, the account is gone, or its stored
   * rules cannot be read. One owner's unreadable rules must not stop the scan for every other item, so that case is
   * logged with the owner's ID only and gives no window; a database failure still stops the run.
   */
  Integer maxAgeDays(UUID ownerId) {
    try {
      return policies.effectiveForRead(ownerId).maxAgeDays();
    } catch (ResponseStatusException refused) {
      if (refused.getStatusCode() != HttpStatus.UNAUTHORIZED)
        LOG.warn("Account rules of owner {} could not be read; their items without an expiry date get no reminder",
          ownerId);
      return null;
    } catch (DataAccessException database) {
      throw database;
    } catch (RuntimeException unreadable) {
      LOG.warn("Account rules of owner {} could not be read; their items without an expiry date get no reminder",
        ownerId);
      return null;
    }
  }
}
