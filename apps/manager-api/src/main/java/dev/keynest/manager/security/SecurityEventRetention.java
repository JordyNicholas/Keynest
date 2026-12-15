package dev.keynest.manager.security;

import dev.keynest.manager.jobs.JobLeases;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.convert.DurationStyle;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * ADR-0027 §7: one instance at a time deletes security events older than {@code keynest.security-events.retention}
 * (default 90 days, D23), five minutes after each start and then once a day, so an instance that restarts often still
 * runs it. A run deletes in batches until none are left, up to {@value #BATCHES} batches of {@value #BATCH_SIZE} rows
 * (the lease is renewed meanwhile), then removes the account ID of events whose account was deleted. Deleting old rows
 * twice is harmless.
 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
final class SecurityEventRetention {
  static final Duration INTERVAL = Duration.ofDays(1);
  static final Duration MIN_RETENTION = Duration.ofDays(1);
  static final Duration MAX_RETENTION = Duration.ofDays(3650);
  static final int BATCH_SIZE = 5_000;
  static final int BATCHES = 2_000;
  private static final Logger LOG = LoggerFactory.getLogger(SecurityEventRetention.class);

  private final SecurityEventStore store;
  private final JobLeases leases;
  private final Duration retention;

  SecurityEventRetention(SecurityEventStore store, JobLeases leases,
    @Value("${keynest.security-events.retention:90d}") String retention) {
    this.store = store;
    this.leases = leases;
    this.retention = retention(retention);
  }

  /** Reads the retention as Spring reads durations ({@code 90d}, {@code PT2160H}); one day to ten years. */
  static Duration retention(String value) {
    Duration parsed;
    try {
      parsed = DurationStyle.detectAndParse(value == null ? "" : value.trim());
    } catch (IllegalArgumentException invalid) {
      throw new IllegalStateException("keynest.security-events.retention must be a duration such as 90d");
    }
    if (parsed.compareTo(MIN_RETENTION) < 0 || parsed.compareTo(MAX_RETENTION) > 0)
      throw new IllegalStateException("keynest.security-events.retention must be between 1d and 3650d");
    return parsed;
  }

  Duration retention() {
    return retention;
  }

  @Scheduled(initialDelayString = "PT5M", fixedDelayString = "PT24H")
  void deleteExpired() {
    try {
      leases.runExclusive("security-event-retention", INTERVAL, () -> {
        int deleted = store.deleteOlderThan(retention, BATCHES, BATCH_SIZE);
        if (deleted >= BATCHES * BATCH_SIZE)
          LOG.warn("Security event retention deleted {} rows and stopped at its limit; the next run continues.",
            deleted);
        else if (deleted > 0)
          LOG.info("Security events older than {} deleted: {}", retention, deleted);
      });
    } catch (RuntimeException failure) {
      LOG.warn("Security event retention unavailable; the next run will retry.");
    }
  }
}
