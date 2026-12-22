package dev.keynest.manager.vault;

import static org.assertj.core.api.Assertions.assertThat;

import dev.keynest.seal.KeynestSeal;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.UUID;
import org.springframework.boot.test.context.SpringBootTest;

/**
 * #449, ADR-0024 §3 "mixed v1 and v2 data works during rollout", with the writer switched back to v1 after a
 * migration: v2 rows still reveal, export and restore, restored items are sealed as v1, and cross-version swaps still
 * fail authentication. The v1 writer cannot migrate, so the rewrap is what an earlier migration under the v2 writer
 * left: the same plaintext as Seal v2 under item AAD v2 for the row's next generation.
 */
@SpringBootTest(properties = {"keynest.rate-limit.enabled=false", "keynest.keyring.enabled=false",
  "keynest.vault.seal-format=v1",
  "spring.datasource.url=jdbc:h2:mem:seal-mixed-rollout-v1-${random.uuid};MODE=PostgreSQL;DB_CLOSE_DELAY=-1"})
class VaultSealMixedRolloutV1WriterIntegrationTest extends VaultSealMixedRolloutIntegrationTest {
  @Override
  int writerSealVersion() {
    return 1;
  }

  @Override
  void rewrap(UUID id) {
    VaultItem row = items.findById(id).orElseThrow();
    String secret = vault.openPassword(row);
    long next = row.getGeneration() + 1;
    byte[] envelope = new KeynestSeal()
      .sealV2(secret.getBytes(StandardCharsets.UTF_8), HexFormat.of().parseHex(keys.getKeyHex()), keys.getKeyId(),
        VaultItemAad.itemV2(row.getUserId(), id, row.getPolicyId(), next))
      .toBytes();
    // The production write path, with its generation check.
    VaultService.store(row,
      new VaultService.Sealed(envelope, VaultItemAad.VERSION_ITEM_V2, next, null, VaultItemMetadata.of(row)));
    items.save(row);
    assertThat(items.findById(id).orElseThrow().getGeneration()).isEqualTo(next);
  }
}
