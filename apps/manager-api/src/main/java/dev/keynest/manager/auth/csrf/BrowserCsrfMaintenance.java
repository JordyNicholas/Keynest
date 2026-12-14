package dev.keynest.manager.auth.csrf;

import org.springframework.beans.factory.annotation.Value;
import java.time.Duration;
import dev.keynest.manager.jobs.JobLeases;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Bounded expiry of browser bootstrap, CSRF binding, admission and client rows (#413 slice 5). One batch of at most 200
 * rows per run, every 30 seconds by default; use-time expiry stays authoritative when this is late. It runs whether or
 * not browser sessions are enabled, so rows left after a rollback still expire.
 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
class BrowserCsrfMaintenance {
  private static final Logger LOG = LoggerFactory.getLogger(BrowserCsrfMaintenance.class);
  private final BrowserCsrfState state;
  private final JobLeases leases;
  private final Duration interval;

  BrowserCsrfMaintenance(BrowserCsrfState state, JobLeases leases,
    @Value("${keynest.browser-session.maintenance-delay:PT30S}") String interval) {
    this.state = state;
    this.leases = leases;
    this.interval = JobLeases.interval(interval);
  }

  @Scheduled(initialDelayString = "${keynest.browser-session.maintenance-delay:PT30S}", fixedDelayString = "${keynest.browser-session.maintenance-delay:PT30S}")
  void clean() {
    try {
      // ADR-0027 §6: one instance at a time.
      leases.runExclusive("browser-csrf-maintenance", interval, state::cleanBatch);
    } catch (RuntimeException failure) {
      LOG.warn("Browser session maintenance unavailable; a later bounded batch will retry.");
    }
  }
}
