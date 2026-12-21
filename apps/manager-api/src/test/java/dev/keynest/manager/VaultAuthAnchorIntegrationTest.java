package dev.keynest.manager;

import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;

/** ADR-0025 §2: the vault API suite with the rollback anchor on, so create, update and delete are recorded. */
@SpringBootTest(properties = {"keynest.vault.anchor.enabled=true", "keynest.vault.automatic-floors=false"})
@AutoConfigureMockMvc
class VaultAuthAnchorIntegrationTest extends VaultAuthIntegrationTest {
}
