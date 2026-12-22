package dev.keynest.manager.vault;

import org.springframework.boot.test.context.SpringBootTest;

/**
 * The item rules backup and restore tests in the plain-again mode (ADR-0035 §7), where items keep their details in the
 * plain columns as an earlier release reads them.
 */
@SpringBootTest(properties = {"keynest.rate-limit.enabled=false", "keynest.vault.metadata=plain"})
class VaultItemRulesRestorePlainMetadataIntegrationTest extends VaultItemRulesRestoreIntegrationTest {
  @Override
  boolean sealed() {
    return false;
  }
}
