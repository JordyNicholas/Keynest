package dev.keynest.manager.run;

import dev.keynest.manager.auth.UserAccount;
import dev.keynest.manager.auth.UserAccountRepository;
import dev.keynest.manager.config.RateLimitProperties;
import dev.keynest.manager.config.RunTokenProperties;
import dev.keynest.manager.limits.RateLimitWindows;
import dev.keynest.manager.runtoken.RunTokenDetails;
import dev.keynest.manager.runtoken.RunTokens;
import dev.keynest.manager.vault.VaultRunItems;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import static dev.keynest.manager.run.RunTokenFailure.Code.*;

/**
 * Uses a run token (ADR-0043 §4): every check runs on every use, in one transaction that also counts and records it.
 * Either every secret is returned or none. Nothing is cached, so a revoked token fails at its next use.
 */
@Service
public class RunSecrets {
  /** The name the per-token count goes under, beside the per-client counts of the rate-limited routes. */
  static final String LIMIT = "run-token";

  /** One secret and the variable it belongs in. */
  public record Secret(String name, String value) {
    @Override
    public String toString() {
      return "RunSecret[redacted]";
    }
  }

  /** What one use returns. */
  public record Released(String tokenName, Instant expiresAt, List<Secret> secrets) {
    public Released {
      secrets = List.copyOf(secrets);
    }

    @Override
    public String toString() {
      return "ReleasedRunSecrets[redacted]";
    }
  }

  private final RunTokenProperties properties;
  private final RunTokens tokens;
  private final VaultRunItems items;
  private final UserAccountRepository users;
  private final RateLimitWindows windows;
  private final RateLimitProperties limits;
  private final TransactionTemplate transaction;

  RunSecrets(RunTokenProperties properties, RunTokens tokens, VaultRunItems items, UserAccountRepository users,
    RateLimitWindows windows, RateLimitProperties limits, PlatformTransactionManager transactions) {
    this.properties = properties;
    this.tokens = tokens;
    this.items = items;
    this.users = users;
    this.windows = windows;
    this.limits = limits;
    transaction = new TransactionTemplate(transactions);
    transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    transaction.setTimeout(30);
  }

  /**
   * The secrets of the token with this digest. Empty when the token is unknown, expired, revoked, not what Keynest
   * sealed, or its owner may no longer sign in: the caller answers all of these alike.
   */
  public Optional<Released> release(byte[] digest) {
    if (!properties.isEnabled())
      throw new RunTokenFailure(RUN_TOKENS_DISABLED);
    try {
      Optional<UUID> token = tokens.find(digest);
      if (token.isEmpty())
        return Optional.empty();
      // Counted per token across all addresses, and only for a token that exists, so made-up ones fill no table.
      if (limits.isEnabled())
        switch (windows.hitKey(LIMIT, token.get().toString())) {
          case ALLOWED -> {
          }
          case LIMITED, FULL -> throw new RunTokenFailure(RUN_RATE_LIMITED);
          case UNAVAILABLE -> throw new RunTokenFailure(RUN_UNAVAILABLE);
        }
      return transaction.execute(status -> use(digest));
    } catch (RunTokenFailure refused) {
      throw refused;
    } catch (RuntimeException unavailable) {
      // The anchor, the keyring or the database can't answer. Never log the cause: it may name envelope or SQL details.
      throw new RunTokenFailure(RUN_UNAVAILABLE);
    }
  }

  /** After how many seconds a token that was used too often can be tried again, at the latest. */
  public int retryAfterSeconds() {
    return limits.getWindowSeconds();
  }

  private Optional<Released> use(byte[] digest) {
    RunTokens.Usable token = tokens.lockForUse(digest).orElse(null);
    if (token == null || users.findById(token.ownerId()).filter(UserAccount::isActivationEligible).isEmpty())
      return Optional.empty();
    RunTokenDetails details = token.details();
    VaultRunItems.Opened opened = items.open(token.ownerId(), details.itemIds());
    if (!opened.unavailable().isEmpty())
      // The rollback leaves the token's last use and count as they were.
      throw new RunTokenFailure(RUN_SECRET_UNAVAILABLE,
        details.variables().stream().filter(variable -> opened.unavailable().contains(variable.itemId()))
          .map(RunTokenDetails.Variable::name).toList());
    tokens.recordUse(token);
    return Optional.of(new Released(details.name(), token.expiresAt(), details.variables().stream()
      .map(variable -> new Secret(variable.name(), opened.secrets().get(variable.itemId()))).toList()));
  }
}
