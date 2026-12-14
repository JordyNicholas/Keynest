package dev.keynest.manager.auth;

import dev.keynest.manager.jobs.JobLeases;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

@Configuration(proxyBeanMethods = false)
@EnableScheduling
class SessionCleanupScheduler {
  private static final Logger LOG = LoggerFactory.getLogger(SessionCleanupScheduler.class);
  private final ExpiredSessionCleanup cleanup;
  private final JobLeases leases;
  private final Duration interval;

  SessionCleanupScheduler(ExpiredSessionCleanup cleanup, JobLeases leases,
    @Value("${keynest.session-cleanup.delay-seconds:300}") long delaySeconds) {
    this.cleanup = cleanup;
    this.leases = leases;
    this.interval = Duration.ofSeconds(delaySeconds);
  }

  @Scheduled(initialDelayString = "${keynest.session-cleanup.delay-seconds:300}", fixedDelayString = "${keynest.session-cleanup.delay-seconds:300}", timeUnit = TimeUnit.SECONDS)
  void clean() {
    try {
      // ADR-0027 §6: one instance at a time.
      leases.runExclusive("session-cleanup", interval, cleanup::cleanBatch);
    } catch (RuntimeException failure) {
      // Do not emit database exception messages, statements, parameters or row metadata.
      LOG.warn("Expired-session cleanup failed; the next scheduled batch will retry.");
    }
  }
}
