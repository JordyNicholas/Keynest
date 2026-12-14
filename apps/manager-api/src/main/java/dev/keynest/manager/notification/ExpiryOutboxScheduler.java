package dev.keynest.manager.notification;

import dev.keynest.manager.jobs.JobLeases;
import java.time.Duration;
import java.time.Instant;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(name = "keynest.notifications.scan-enabled", havingValue = "true")
class ExpiryOutboxScheduler {
  private final ExpiryOutbox outbox;
  private final JobLeases leases;
  private final Duration interval;

  ExpiryOutboxScheduler(ExpiryOutbox outbox, JobLeases leases,
    @Value("${keynest.notifications.scan-delay:PT5M}") String interval) {
    this.outbox = outbox;
    this.leases = leases;
    this.interval = JobLeases.interval(interval);
  }

  @Scheduled(fixedDelayString = "${keynest.notifications.scan-delay:PT5M}")
  void scan() {
    // ADR-0027 §6: one instance at a time; a concurrent enqueue is already harmless.
    leases.runExclusive("expiry-outbox-scan", interval, () -> outbox.enqueueDue(Instant.now()));
  }
}
