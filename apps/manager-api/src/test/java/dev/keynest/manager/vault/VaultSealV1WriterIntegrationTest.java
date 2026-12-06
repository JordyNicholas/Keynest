package dev.keynest.manager.vault;

import org.springframework.boot.test.context.SpringBootTest;

/** Default writer (v1) with dual read. */
@SpringBootTest(properties = "keynest.rate-limit.enabled=false")
class VaultSealV1WriterIntegrationTest extends VaultSealFormatContract {
  @Override
  byte writtenVersion() {
    return 1;
  }
}
