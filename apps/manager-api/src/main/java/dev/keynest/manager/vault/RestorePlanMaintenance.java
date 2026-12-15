package dev.keynest.manager.vault;

import dev.keynest.manager.jobs.JobLeases;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * ADR-0027 §4 and §6: one instance at a time removes expired restore plans every minute, so an unused plan's
 * ciphertext does not outlive its five minutes by more than about a minute. Issuing a plan also removes expired ones.
 * Removing an expired plan twice is harmless.
 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
class RestorePlanMaintenance {
  static final Duration CLEANUP_INTERVAL = Duration.ofMinutes(1);
  private static final Logger LOG = LoggerFactory.getLogger(RestorePlanMaintenance.class);

  private final VaultRestorePlans plans;
  private final JobLeases leases;

  RestorePlanMaintenance(VaultRestorePlans plans, JobLeases leases) {
    this.plans = plans;
    this.leases = leases;
  }

  @Scheduled(initialDelayString = "PT1M", fixedDelayString = "PT1M")
  void removeExpired() {
    try {
      leases.runExclusive("restore-plan-cleanup", CLEANUP_INTERVAL, plans::removeExpired);
    } catch (RuntimeException failure) {
      LOG.warn("Restore plan cleanup unavailable; the next run will retry.");
    }
  }
}
