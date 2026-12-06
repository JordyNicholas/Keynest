package dev.keynest.manager.vault;

import org.springframework.boot.test.context.SpringBootTest;

/** Operator-selected v2 writer with dual read. */
@SpringBootTest(properties = {"keynest.rate-limit.enabled=false", "keynest.vault.seal-format=v2"})
class VaultSealV2WriterIntegrationTest extends VaultSealFormatContract {
  @Override
  byte writtenVersion() {
    return 2;
  }
}
