package dev.keynest.manager.vault;

import org.springframework.boot.test.context.SpringBootTest;

/**
 * ADR-0026 §1: the native restore suite on a new installation with the keyring on, so restored items are sealed with
 * the receiving user's data key, as Seal v2, inside the restore transaction.
 */
@SpringBootTest(properties = {"keynest.keyring.enabled=true",
  "spring.datasource.url=jdbc:h2:mem:restore-datakeys-${random.uuid};MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
  "keynest.rate-limit.enabled=false"})
class VaultRestoreDataKeyIntegrationTest extends VaultRestoreIntegrationTest {
}
