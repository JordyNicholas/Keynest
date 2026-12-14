package dev.keynest.manager.vault;

import java.time.Duration;
import dev.keynest.manager.jobs.JobLeases;
import dev.keynest.manager.keyring.KeyringJobLock;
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
  private final KeyringJobLock jobs;
  private final JobLeases leases;
  private final Duration interval;

  VaultDataKeyResealScheduler(VaultDataKeyReseal reseal, KeyringJobLock jobs, JobLeases leases,
    @Value("${keynest.keyring.reseal.interval-millis:30000}") long intervalMillis) {
    if (intervalMillis < 1000 || intervalMillis > 3_600_000)
      throw new IllegalStateException("keynest.keyring.reseal.interval-millis must be 1000 to 3600000");
    this.reseal = reseal;
    this.jobs = jobs;
    this.leases = leases;
    this.interval = Duration.ofMillis(intervalMillis);
  }

  @Scheduled(initialDelayString = "${keynest.keyring.reseal.interval-millis:30000}", fixedDelayString = "${keynest.keyring.reseal.interval-millis:30000}")
  void tick() {
    // ADR-0026 §3: never while a scheduled master key rotation runs; the next tick goes on.
    if (!jobs.tryLock())
      return;
    try {
      // ADR-0027 §6: one instance at a time; each user is resealed under their row lock either way.
      leases.runExclusive("keyring-data-key-reseal", interval, reseal::runBatch);
    } catch (RuntimeException failure) {
      LOG.warn("Data key reseal batch unavailable; a later batch will retry.");
    } finally {
      jobs.unlock();
    }
  }
}
