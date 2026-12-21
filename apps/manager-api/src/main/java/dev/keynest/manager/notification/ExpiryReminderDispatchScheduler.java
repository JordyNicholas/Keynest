package dev.keynest.manager.notification;

import dev.keynest.manager.jobs.JobLeases;
import java.time.Clock;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(name = "keynest.notifications.dispatch-enabled", havingValue = "true")
class ExpiryReminderDispatchScheduler {
  private final ExpiryReminderDispatcher dispatcher;
  private final JobLeases leases;
  private final Duration interval;

  ExpiryReminderDispatchScheduler(JdbcTemplate jdbc, ExpiryReminderClaims claims, ExpiryReminderTiming timing,
    AccountExpiryWindows accounts, ExpiryReminderDispatcher.Delivery delivery, JobLeases leases,
    @Value("${keynest.notifications.dispatch-delay:PT1M}") String interval) {
    dispatcher = new ExpiryReminderDispatcher(jdbc, claims, timing, accounts, Clock.systemUTC(), delivery);
    this.leases = leases;
    this.interval = JobLeases.interval(interval);
  }

  @Scheduled(initialDelayString = "${keynest.notifications.dispatch-delay:PT1M}", fixedDelayString = "${keynest.notifications.dispatch-delay:PT1M}")
  void dispatch() {
    // ADR-0027 §6: one instance at a time; reminder claims already keep a reminder from going out twice.
    leases.runExclusive("expiry-reminder-dispatch", interval, dispatcher::dispatchBatch);
  }
}
