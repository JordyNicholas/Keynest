package dev.keynest.manager.agent;

import dev.keynest.manager.agent.AgentConnectionStore.End;
import java.time.Clock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.stereotype.Component;

/**
 * Before the web server accepts requests, ends every connection that this start no longer allows (ADR-0044 §4): all of
 * them with the switch off, so turning it on again doesn't bring one back, and with it on those made for another Keynest
 * address or for a known agent that this release no longer lists. Only a count is logged.
 */
@Component
@DependsOnDatabaseInitialization
class AgentConnectionStartup implements InitializingBean {
  private static final Logger LOG = LoggerFactory.getLogger(AgentConnectionStartup.class);
  private final AgentConnectionStore store;
  private final AgentAddresses addresses;
  private final Clock clock;

  AgentConnectionStartup(AgentConnectionStore store, AgentAddresses addresses, Clock clock) {
    this.store = store;
    this.addresses = addresses;
    this.clock = clock;
  }

  @Override
  public void afterPropertiesSet() {
    if (!store.anyLive())
      return;
    var now = clock.instant();
    int ended = addresses.enabled()
      ? store.endOtherAddresses(addresses.resource(), now) + store.endUnknownAgents(KnownAgents.ids(), now)
      : store.endAll(End.SWITCHED_OFF, now);
    if (ended > 0)
      LOG.warn("{} AI agent connections ended at start: agent tools are off, or Keynest's address or its list of known "
        + "agents changed.", ended);
  }
}
