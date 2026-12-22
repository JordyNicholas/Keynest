package dev.keynest.manager.vault;

import org.springframework.boot.test.context.SpringBootTest;

/**
 * The item rules tests in the plain-again mode (ADR-0035 §7): items keep their details in the plain columns, as an
 * earlier release reads them, and an item rules string edited in the database is not used.
 */
@SpringBootTest(properties = {"keynest.rate-limit.enabled=false", "keynest.vault.metadata=plain"})
class VaultItemRulesPlainMetadataIntegrationTest extends VaultItemRulesIntegrationTest {
  @Override
  boolean sealed() {
    return false;
  }
}
