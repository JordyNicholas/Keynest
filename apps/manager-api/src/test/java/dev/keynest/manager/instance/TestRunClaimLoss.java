package dev.keynest.manager.instance;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * In the test JVM a lost installation claim is logged, not answered with an exit (ADR-0027 §8). Spring keeps test
 * contexts cached after their class ends, and a class's PostgreSQL container stops then: the claim of such a context
 * can no longer be renewed, and the production exit would stop every later test. Writes and keyring jobs are still
 * refused after the loss. Component scanning picks this up for every context in the test run; a test that records
 * losses itself marks its own action as primary.
 */
@Component
class TestRunClaimLoss implements ClaimLossAction {
  private static final Logger LOG = LoggerFactory.getLogger(TestRunClaimLoss.class);

  @Override
  public void lost() {
    LOG.warn("Installation claim lost in a test context; the test JVM keeps running (ADR-0027 §8).");
  }
}
