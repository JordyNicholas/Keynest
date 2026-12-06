package dev.keynest.manager.vault;

import org.springframework.boot.test.context.SpringBootTest;

/** #449 / ADR-0024 §3: the native restore suite with the v2 writer, so restored items are sealed as v2. */
@SpringBootTest(properties = {"keynest.rate-limit.enabled=false", "keynest.vault.seal-format=v2"})
class VaultRestoreSealV2IntegrationTest extends VaultRestoreIntegrationTest {
}
