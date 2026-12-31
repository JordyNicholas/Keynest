package dev.keynest.manager.runtoken;

import dev.keynest.manager.jobs.JobLeases;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * ADR-0043 §5 with ADR-0027 §6: one instance at a time deletes run tokens that expired or can no longer be opened, every
 * hour and whatever the switch says.
 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
class RunTokenMaintenance {
  static final Duration INTERVAL = Duration.ofHours(1);
  private static final Logger LOG = LoggerFactory.getLogger(RunTokenMaintenance.class);

  private final RunTokens tokens;
  private final JobLeases leases;

  RunTokenMaintenance(RunTokens tokens, JobLeases leases) {
    this.tokens = tokens;
    this.leases = leases;
  }

  @Scheduled(initialDelayString = "PT3M", fixedDelayString = "PT1H")
  void removeUnusable() {
    try {
      leases.runExclusive("run-token-cleanup", INTERVAL, () -> {
        int deleted = tokens.removeUnusable();
        if (deleted > 0)
          LOG.info("{} run tokens deleted: expired, or made without a data key.", deleted);
      });
    } catch (RuntimeException failure) {
      LOG.warn("Run token cleanup unavailable; the next run will retry.");
    }
  }
}
