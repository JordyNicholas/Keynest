package dev.keynest.manager.keyring;

import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Drops idle data keys from the cache once a minute, so a key leaves memory within a minute of its idle timeout even
 * when no vault request arrives (ADR-0026 §1). Reads and writes also evict idle entries as they go.
 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
class DataKeyCacheMaintenance {
  private final VaultKeys keys;

  DataKeyCacheMaintenance(VaultKeys keys) {
    this.keys = keys;
  }

  @Scheduled(initialDelay = 60000, fixedDelay = 60000)
  void evictIdleKeys() {
    keys.evictIdleKeys();
  }
}
