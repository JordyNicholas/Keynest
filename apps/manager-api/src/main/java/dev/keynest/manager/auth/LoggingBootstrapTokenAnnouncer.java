package dev.keynest.manager.auth;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Default announcer. Writing the token to the log is the one deliberate exception to the no-raw-tokens-in-logs rule
 * (ADR-0023, AGENTS.md): it grants only the first owner's creation, once, within a bounded window.
 */
@Component
class LoggingBootstrapTokenAnnouncer implements BootstrapTokenAnnouncer {
  private static final Logger LOG = LoggerFactory.getLogger("keynest.setup");

  @Override
  public void announce(String token, long validMinutes) {
    LOG.warn("KEYNEST SETUP TOKEN: {} (creates the first owner; single use; valid {} minutes; open /setup)", token,
      validMinutes);
  }
}
