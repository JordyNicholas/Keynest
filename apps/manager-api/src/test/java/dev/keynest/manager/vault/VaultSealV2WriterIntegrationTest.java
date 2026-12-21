package dev.keynest.manager.vault;

import org.springframework.boot.test.context.SpringBootTest;

/** Operator-selected v2 writer with dual read. */
// Plants v1 and legacy rows after startup, so the automatic floors (ADR-0033 T05) stay off.
@SpringBootTest(properties = {"keynest.rate-limit.enabled=false", "keynest.vault.seal-format=v2",
  "keynest.vault.automatic-floors=false"})
class VaultSealV2WriterIntegrationTest extends VaultSealFormatContract {
  @Override
  byte writtenVersion() {
    return 2;
  }
}
