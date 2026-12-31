package dev.keynest.manager.runtoken;

import dev.keynest.manager.auth.UserAccountRepository;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.context.ApplicationContext;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Test access to what the cleanup job and the store do, without a browser session. */
public final class RunTokenTestAccess {
  private RunTokenTestAccess() {
  }

  public static int removeUnusable(RunTokens tokens) {
    return tokens.removeUnusable();
  }

  /** Makes a token as the account route does, under the key the server writes with now. */
  public static RunTokens.Issued issue(ApplicationContext context, UUID owner, String name) {
    return issue(context, owner, name, "SECRET", UUID.randomUUID());
  }

  public static RunTokens.Issued issue(ApplicationContext context, UUID owner, String name, String variable,
    UUID item) {
    var users = context.getBean(UserAccountRepository.class);
    return new TransactionTemplate(context.getBean(PlatformTransactionManager.class)).execute(status -> {
      users.findForPolicyUpdate(owner).orElseThrow();
      return context.getBean(RunTokens.class).issue(owner,
        new RunTokenDetails(name, List.of(new RunTokenDetails.Variable(variable, item))), 30);
    });
  }

  /** What a use would find: the token's name, or empty when it is refused. */
  public static Optional<String> used(ApplicationContext context, String token) {
    byte[] digest = RunTokens.digestOf(token).orElseThrow();
    return new TransactionTemplate(context.getBean(PlatformTransactionManager.class))
      .execute(status -> context.getBean(RunTokens.class).lockForUse(digest).map(usable -> usable.details().name()));
  }
}
