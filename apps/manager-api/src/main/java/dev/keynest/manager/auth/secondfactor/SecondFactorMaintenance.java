package dev.keynest.manager.auth.secondfactor;

import dev.keynest.manager.jobs.JobLeases;
import java.time.Clock;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * ADR-0029 with ADR-0027 §6: one instance at a time removes expired sign-in challenges and unconfirmed setups every
 * minute. Neither is accepted after it expires in any case; this only keeps them from staying in the database.
 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
class SecondFactorMaintenance {
  static final Duration CLEANUP_INTERVAL = Duration.ofMinutes(1);
  private static final Logger LOG = LoggerFactory.getLogger(SecondFactorMaintenance.class);

  private final SecondFactorStore store;
  private final JobLeases leases;
  private final Clock clock;

  SecondFactorMaintenance(SecondFactorStore store, JobLeases leases, Clock clock) {
    this.store = store;
    this.leases = leases;
    this.clock = clock;
  }

  @Scheduled(initialDelayString = "PT1M", fixedDelayString = "PT1M")
  void removeExpired() {
    try {
      leases.runExclusive("second-factor-cleanup", CLEANUP_INTERVAL, () -> store.removeExpired(clock.instant()));
    } catch (RuntimeException failure) {
      LOG.warn("Second-factor cleanup unavailable; the next run will retry.");
    }
  }
}
