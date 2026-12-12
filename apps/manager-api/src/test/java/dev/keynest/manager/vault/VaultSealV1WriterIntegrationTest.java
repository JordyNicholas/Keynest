package dev.keynest.manager.vault;

import org.springframework.boot.test.context.SpringBootTest;

/** Default writer (v1) with dual read. */
// The Seal v1 writer exists only with the environment key: the keyring stays off (ADR-0026 keyring-off mode).
@SpringBootTest(properties = {"keynest.rate-limit.enabled=false", "keynest.keyring.enabled=false"})
class VaultSealV1WriterIntegrationTest extends VaultSealFormatContract {
  @Override
  byte writtenVersion() {
    return 1;
  }
}
