package dev.keynest.manager.helper;

import dev.keynest.manager.config.AgentRunProperties;
import dev.keynest.manager.jobs.JobLeases;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * ADR-0047 §7: before the web server accepts requests, a start with the switch off ends everything, so turning it on
 * again doesn't bring anything back. Every minute, on one API instance at a time and whatever the switch says, what is
 * over goes.
 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@DependsOnDatabaseInitialization
class HelperMaintenance implements InitializingBean {
  static final Duration INTERVAL = Duration.ofMinutes(1);
  private static final Logger LOG = LoggerFactory.getLogger(HelperMaintenance.class);

  private final HelperEndings endings;
  private final JobLeases leases;
  private final AgentRunProperties properties;
  private final Duration receipts;

  /** Receipts stay as long as security events do (ADR-0047 §8); that setting is checked where it belongs. */
  HelperMaintenance(HelperEndings endings, JobLeases leases, AgentRunProperties properties,
    @Value("${keynest.security-events.retention:90d}") Duration receipts) {
    this.endings = endings;
    this.leases = leases;
    this.properties = properties;
    this.receipts = receipts;
  }

  @Override
  public void afterPropertiesSet() {
    if (properties.isEnabled())
      return;
    int ended = endings.endEverything();
    if (ended > 0)
      LOG.warn(
        "{} agent run rows (helper sessions, tasks, permissions to ask and open runs) ended at start: agent runs are off.",
        ended);
  }

  @Scheduled(initialDelayString = "PT40S", fixedDelayString = "PT1M")
  void run() {
    try {
      leases.runExclusive("agent-helper-cleanup", INTERVAL, () -> endings.removeOver(receipts));
    } catch (RuntimeException failure) {
      LOG.warn("Agent helper clean-up unavailable; the next run will retry.");
    }
  }
}
