package dev.keynest.manager.vault;

import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;

/** #449 / ADR-0024 §3: the native export suite over v2 rows. */
@SpringBootTest(properties = {"keynest.rate-limit.enabled=false", "keynest.vault.seal-format=v2"})
@AutoConfigureMockMvc
class VaultExportSealV2IntegrationTest extends VaultExportIntegrationTest {
}
