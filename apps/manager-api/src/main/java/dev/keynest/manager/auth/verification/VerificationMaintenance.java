package dev.keynest.manager.auth.verification;

import java.time.Duration;
import dev.keynest.manager.jobs.JobLeases;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/** Retention only: never claims jobs, sends mail or activates an account. */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
class VerificationMaintenance {
  private static final Logger LOG = LoggerFactory.getLogger(VerificationMaintenance.class);
  private static final Duration INTERVAL = Duration.ofSeconds(60);
  private final VerificationStore store;
  private final JobLeases leases;

  VerificationMaintenance(VerificationStore store, JobLeases leases) {
    this.store = store;
    this.leases = leases;
  }

  @Scheduled(initialDelay = 60000, fixedDelay = 60000)
  void clean() {
    try {
      // ADR-0027 §6: one instance at a time.
      leases.runExclusive("verification-maintenance", INTERVAL, store::cleanBatch);
    } catch (RuntimeException failure) {
      LOG.warn("Verification maintenance unavailable; a later bounded batch will retry.");
    }
  }
}
