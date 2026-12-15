package dev.keynest.manager.limits;

import dev.keynest.manager.jobs.JobLeases;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * ADR-0027 §3 and §6: each instance refreshes the sign-in budget and known-client row counts every ten seconds, and one
 * instance at a time removes finished budgets and expired known-client markers every minute, in batches of
 * {@value LoginBudgets#CLEANUP_BATCH} rows. A removed row is one that no longer limits anything, so removing it twice is
 * harmless.
 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
class LoginBudgetMaintenance {
  static final Duration CLEANUP_INTERVAL = Duration.ofMinutes(1);
  static final int CLEANUP_BATCHES = 10;
  private static final Logger LOG = LoggerFactory.getLogger(LoginBudgetMaintenance.class);

  private final LoginBudgets budgets;
  private final JobLeases leases;

  LoginBudgetMaintenance(LoginBudgets budgets, JobLeases leases) {
    this.budgets = budgets;
    this.leases = leases;
  }

  @Scheduled(initialDelayString = "PT10S", fixedDelayString = "PT10S")
  void refreshCounts() {
    try {
      budgets.refreshCounts();
    } catch (RuntimeException failure) {
      LOG.warn("Sign-in budget count refresh unavailable; the next run will retry.");
    }
  }

  @Scheduled(initialDelayString = "PT1M", fixedDelayString = "PT1M")
  void removeExpired() {
    try {
      leases.runExclusive("login-budget-cleanup", CLEANUP_INTERVAL, () -> budgets.removeExpired(CLEANUP_BATCHES));
    } catch (RuntimeException failure) {
      LOG.warn("Sign-in budget cleanup unavailable; the next run will retry.");
    }
  }
}
