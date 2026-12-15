package dev.keynest.manager.limits;

import com.zaxxer.hikari.HikariConfig;
import dev.keynest.manager.auth.LoginAttemptLimiter;
import dev.keynest.manager.config.LoginThrottleProperties;
import dev.keynest.manager.keyring.LimitsKey;
import dev.keynest.manager.keyring.LimitsKeys;
import java.time.Duration;
import org.springframework.jdbc.core.JdbcTemplate;

/** A sign-in limiter on its own migrated database, with a way to move the stored times back, for tests. */
public final class LoginLimiterHarness implements AutoCloseable {
  private final LimiterPool pool;
  private final LoginBudgets budgets;
  private final LoginAttemptLimiter limiter;

  public LoginLimiterHarness(LoginThrottleProperties properties) {
    this(LimitsFixture.h2(), properties, LimitsKeys.random());
  }

  /** Another instance on {@code database}; instances that share a database and a key share their budgets. */
  public LoginLimiterHarness(HikariConfig database, LoginThrottleProperties properties, LimitsKey key) {
    HikariConfig settings = new HikariConfig();
    settings.setJdbcUrl(database.getJdbcUrl());
    settings.setUsername(database.getUsername());
    settings.setPassword(database.getPassword());
    pool = new LimiterPool(settings);
    budgets = new LoginBudgets(pool, properties, Duration.ZERO);
    limiter = new LoginAttemptLimiter(properties, budgets, key);
  }

  /** A limiter on a migrated H2 database of its own. */
  public static LoginAttemptLimiter limiter(LoginThrottleProperties properties) {
    return new LoginLimiterHarness(properties).limiter();
  }

  /** A limiter whose database cannot be reached. */
  public static LoginAttemptLimiter unavailable(LoginThrottleProperties properties) {
    LoginLimiterHarness harness = new LoginLimiterHarness(properties);
    harness.close();
    return harness.limiter();
  }

  public LoginAttemptLimiter limiter() {
    return limiter;
  }

  public LoginBudgets budgets() {
    return budgets;
  }

  public JdbcTemplate jdbc() {
    return pool.jdbc();
  }

  /** Moves every stored time back by {@code seconds}, as if that much time had passed. */
  public void advance(long seconds) {
    String back = " - (CAST(? AS BIGINT) * INTERVAL '1' SECOND)";
    JdbcTemplate jdbc = pool.jdbc();
    jdbc.update(
      "UPDATE login_budgets SET window_until = window_until" + back + ", cooldown_until = cooldown_until" + back,
      seconds, seconds);
    jdbc.update("UPDATE login_known_clients SET known_until = known_until" + back, seconds);
  }

  @Override
  public void close() {
    pool.close();
  }
}
