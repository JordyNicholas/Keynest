package dev.keynest.manager.limits;

import dev.keynest.manager.config.RateLimitProperties;
import dev.keynest.manager.jobs.JobLeases;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * ADR-0027 §2 and §6: each instance refreshes the rate limit table's row count every ten seconds, and one instance at a
 * time removes expired windows every minute, in batches of {@value RateLimitWindows#CLEANUP_BATCH} rows. Removing an
 * expired window is safe to repeat: the next request for its key starts a new window either way. Requests also recount
 * when this job's refresh is late (see {@link RateLimitWindows}).
 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
class RateLimitMaintenance {
  static final Duration CLEANUP_INTERVAL = Duration.ofMinutes(1);
  static final int CLEANUP_BATCHES = 10;
  private static final Logger LOG = LoggerFactory.getLogger(RateLimitMaintenance.class);

  private final RateLimitWindows windows;
  private final JobLeases leases;
  private final RateLimitProperties properties;

  RateLimitMaintenance(RateLimitWindows windows, JobLeases leases, RateLimitProperties properties) {
    this.windows = windows;
    this.leases = leases;
    this.properties = properties;
  }

  @Scheduled(initialDelayString = "PT10S", fixedDelayString = "PT10S")
  void refreshCount() {
    if (properties.isEnabled())
      windows.refreshCount();
  }

  @Scheduled(initialDelayString = "PT1M", fixedDelayString = "PT1M")
  void removeExpired() {
    // While the limits are off, leftover rows stay until they are back on; starting the pool here would hold a connection.
    if (!properties.isEnabled())
      return;
    try {
      leases.runExclusive("rate-limit-cleanup", CLEANUP_INTERVAL, () -> windows.removeExpired(CLEANUP_BATCHES));
    } catch (RuntimeException failure) {
      LOG.warn("Rate limit cleanup unavailable; the next run will retry.");
    }
  }
}
