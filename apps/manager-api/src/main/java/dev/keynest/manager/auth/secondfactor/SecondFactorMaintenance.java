package dev.keynest.manager.auth.secondfactor;

import dev.keynest.manager.jobs.JobLeases;
import java.time.Clock;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * ADR-0029 with ADR-0027 §6: one instance at a time removes expired sign-in challenges and unconfirmed setups every
 * minute. Neither is accepted after it expires in any case; this only keeps them from staying in the database. The same
 * run removes expired passkey challenges, and passkeys whose owner no longer has two-step sign-in on (ADR-0034 §9).
 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
class SecondFactorMaintenance {
  static final Duration CLEANUP_INTERVAL = Duration.ofMinutes(1);
  private static final Logger LOG = LoggerFactory.getLogger(SecondFactorMaintenance.class);

  private final SecondFactorStore store;
  private final PasskeyStore passkeys;
  private final PasskeySettings settings;
  private final JobLeases leases;
  private final Clock clock;

  SecondFactorMaintenance(SecondFactorStore store, PasskeyStore passkeys, PasskeySettings settings, JobLeases leases,
    Clock clock) {
    this.passkeys = passkeys;
    this.settings = settings;
    this.store = store;
    this.leases = leases;
    this.clock = clock;
  }

  @Scheduled(initialDelayString = "PT1M", fixedDelayString = "PT1M")
  void removeExpired() {
    try {
      leases.runExclusive("second-factor-cleanup", CLEANUP_INTERVAL, () -> {
        store.removeExpired(clock.instant());
        passkeys.removeExpired(clock.instant());
      });
    } catch (RuntimeException failure) {
      LOG.warn("Second-factor cleanup unavailable; the next run will retry.");
    }
  }

  /**
   * ADR-0034 §2: with passkeys off on this installation, Passkey required is not enforced, so authenticator codes work
   * again for those accounts. The operator is told how many.
   */
  @org.springframework.context.event.EventListener(org.springframework.boot.context.event.ApplicationReadyEvent.class)
  void reportUnenforcedSwitch() {
    if (settings.enabled())
      return;
    try {
      long accounts = passkeys.requiredAccounts();
      if (accounts > 0)
        LOG.warn("Passkeys are off on this installation, so Passkey required is not enforced for {} account(s); "
          + "authenticator codes work for them until passkeys are on again.", accounts);
    } catch (RuntimeException unavailable) {
      LOG.warn("Could not count accounts with Passkey required.");
    }
  }
}
