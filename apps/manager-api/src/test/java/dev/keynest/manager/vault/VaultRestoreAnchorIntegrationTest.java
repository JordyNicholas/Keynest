package dev.keynest.manager.vault;

import org.springframework.boot.test.context.SpringBootTest;

/**
 * ADR-0025 §2: the native restore suite with the rollback anchor on, so new and overwritten rows are recorded in the
 * receiving user's anchor log inside the restore transaction.
 */
@SpringBootTest(properties = {"keynest.keyring.enabled=true", "keynest.vault.anchor.enabled=true",
  "spring.datasource.url=jdbc:h2:mem:restore-anchor-${random.uuid};MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
  "keynest.rate-limit.enabled=false"})
class VaultRestoreAnchorIntegrationTest extends VaultRestoreIntegrationTest {
}
