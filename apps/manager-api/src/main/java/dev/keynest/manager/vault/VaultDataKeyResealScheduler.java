package dev.keynest.manager.vault;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Runs the data key reseal (ADR-0026 §3) whenever the keyring is on. It needs no operator switch: a retiring data key
 * comes only from the encryption threshold or a data key rotation by code, and its items should move as soon as they
 * can. Without retiring keys, a batch is one small query.
 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(prefix = "keynest.keyring", name = "enabled", havingValue = "true", matchIfMissing = true)
class VaultDataKeyResealScheduler {
  private static final Logger LOG = LoggerFactory.getLogger(VaultDataKeyResealScheduler.class);
  private final VaultDataKeyReseal reseal;

  VaultDataKeyResealScheduler(VaultDataKeyReseal reseal,
    @Value("${keynest.keyring.reseal.interval-millis:30000}") long intervalMillis) {
    if (intervalMillis < 1000 || intervalMillis > 3_600_000)
      throw new IllegalStateException("keynest.keyring.reseal.interval-millis must be 1000 to 3600000");
    this.reseal = reseal;
  }

  @Scheduled(initialDelayString = "${keynest.keyring.reseal.interval-millis:30000}", fixedDelayString = "${keynest.keyring.reseal.interval-millis:30000}")
  void tick() {
    try {
      reseal.runBatch();
    } catch (RuntimeException failure) {
      LOG.warn("Data key reseal batch unavailable; a later batch will retry.");
    }
  }
}
