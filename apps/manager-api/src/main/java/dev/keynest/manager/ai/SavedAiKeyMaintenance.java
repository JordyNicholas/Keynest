package dev.keynest.manager.ai;

import dev.keynest.manager.auth.AiKeyConfirmations;
import dev.keynest.manager.jobs.JobLeases;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * ADR-0041 §4 with ADR-0027 §6: one instance at a time deletes saved AI provider keys that are no longer used or can no
 * longer be used, every hour and whatever the switch says.
 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
class SavedAiKeyMaintenance {
  static final Duration INTERVAL = Duration.ofHours(1);
  private static final Logger LOG = LoggerFactory.getLogger(SavedAiKeyMaintenance.class);

  private final SavedAiKeys keys;
  private final AiKeyConfirmations confirmations;
  private final JobLeases leases;

  SavedAiKeyMaintenance(SavedAiKeys keys, AiKeyConfirmations confirmations, JobLeases leases) {
    this.keys = keys;
    this.confirmations = confirmations;
    this.leases = leases;
  }

  @Scheduled(initialDelayString = "PT2M", fixedDelayString = "PT1H")
  void removeUnusable() {
    try {
      leases.runExclusive("saved-ai-key-cleanup", INTERVAL, () -> {
        confirmations.removeExpired();
        int deleted = keys.removeUnusable();
        if (deleted > 0)
          LOG.info("{} saved AI provider keys deleted: unused for 90 days, or saved under an earlier two-step sign-in "
            + "or without a data key.", deleted);
      });
    } catch (RuntimeException failure) {
      LOG.warn("Saved AI provider key cleanup unavailable; the next run will retry.");
    }
  }
}
