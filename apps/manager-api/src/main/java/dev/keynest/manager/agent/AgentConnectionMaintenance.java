package dev.keynest.manager.agent;

import dev.keynest.manager.jobs.JobLeases;
import dev.keynest.manager.security.SecurityEventLogger;
import java.time.Clock;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.convert.DurationStyle;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Every minute, on one API instance at a time and whatever the switch says (ADR-0044 §4 and §7): ends connections that
 * expired or were never collected, records the endings that no request recorded, and deletes rows that ended longer ago
 * than security events are kept, so an event can always be matched to its agent.
 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
class AgentConnectionMaintenance {
  static final Duration INTERVAL = Duration.ofMinutes(1);
  static final int BATCH = 500;
  private static final Logger LOG = LoggerFactory.getLogger(AgentConnectionMaintenance.class);

  private final AgentConnectionStore store;
  private final SecurityEventLogger events;
  private final JobLeases leases;
  private final Clock clock;
  private final Duration retention;

  AgentConnectionMaintenance(AgentConnectionStore store, SecurityEventLogger events, JobLeases leases, Clock clock,
    @Value("${keynest.security-events.retention:90d}") String retention) {
    this.store = store;
    this.events = events;
    this.leases = leases;
    this.clock = clock;
    // The value was checked by SecurityEventRetention, which refuses the start when it isn't a duration.
    this.retention = DurationStyle.detectAndParse(retention.trim());
  }

  @Scheduled(initialDelayString = "PT30S", fixedDelayString = "PT1M")
  void run() {
    try {
      leases.runExclusive("agent-connection-cleanup", INTERVAL, this::sweep);
    } catch (RuntimeException failure) {
      LOG.warn("AI agent connection clean-up unavailable; the next run will retry.");
    }
  }

  void sweep() {
    var now = clock.instant();
    store.endExpired(now);
    for (var ended : store.unrecorded(BATCH))
      if (store.markRecorded(ended.id()))
        events.recordAgentEnd(ended.ownerId(), ended.id());
    store.deleteEndedBefore(now.minus(retention));
  }
}
