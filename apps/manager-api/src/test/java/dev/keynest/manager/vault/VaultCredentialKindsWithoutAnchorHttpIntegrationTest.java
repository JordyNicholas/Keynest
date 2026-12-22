package dev.keynest.manager.vault;

import org.springframework.boot.test.context.SpringBootTest;

/**
 * The credential kinds tests with the rollback anchor off: a row whose kind a database writer changed is refused by the
 * policy ID check (ADR-0031 §2), which the anchor otherwise reaches first (ADR-0035 §5).
 */
@SpringBootTest(properties = {"keynest.vault.anchor.enabled=false", "keynest.rate-limit.enabled=false"})
class VaultCredentialKindsWithoutAnchorHttpIntegrationTest extends VaultCredentialKindsHttpIntegrationTest {
  @Override
  String mismatchReason() {
    return "kind_mismatch";
  }

  @Override
  String mismatchCode() {
    return "VAULT_ITEM_KIND_MISMATCH";
  }

  @Override
  String mismatchHealthReason() {
    return "VAULT_ITEM_KIND_MISMATCH";
  }

  @Override
  int mismatchWriteStatus() {
    return 200;
  }
}
