package dev.keynest.manager.agent;

import dev.keynest.manager.auth.UserAccountRepository;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** Runs a change under the owner's row lock, so a limit per owner holds for requests sent at once. */
@Component
class OwnerLock {
  private final UserAccountRepository users;
  private final TransactionTemplate transactions;

  OwnerLock(UserAccountRepository users, PlatformTransactionManager manager) {
    this.users = users;
    this.transactions = new TransactionTemplate(manager);
    transactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    transactions.setTimeout(10);
  }

  /** Does nothing when the owner's account is gone. */
  void locked(UUID owner, Runnable change) {
    transactions.executeWithoutResult(status -> {
      if (users.findForPolicyUpdate(owner).isPresent())
        change.run();
    });
  }
}
