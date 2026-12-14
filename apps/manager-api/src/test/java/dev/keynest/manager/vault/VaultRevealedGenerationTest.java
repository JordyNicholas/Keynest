package dev.keynest.manager.vault;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * ADR-0025 §3: a reveal reports a generation only for a row opened under item AAD v2, because only that decryption
 * proves the generation; the browser check must never record one the server merely read from a column.
 */
class VaultRevealedGenerationTest {
  private static VaultItem row(Integer aadVersion) {
    Instant now = Instant.now();
    return new VaultItem(UUID.randomUUID(), UUID.randomUUID(), "Synthetic", null, null, new byte[]{1}, "policy",
      aadVersion, null, now, 14, now, now);
  }

  @Test
  void onlyItemAadV2RowsReportTheirGeneration() {
    VaultItem current = row(VaultItemAad.VERSION_ITEM_V2);
    assertThat(VaultService.revealedGeneration(current)).isEqualTo(1L);
    current.setEnvelopeBytes(new byte[]{2});
    assertThat(VaultService.revealedGeneration(current)).isEqualTo(2L);
  }

  @Test
  void rowsBelowItemAadV2ReportNoGeneration() {
    assertThat(VaultService.revealedGeneration(row(VaultItemAad.VERSION_ITEM_V1))).isNull();
    assertThat(VaultService.revealedGeneration(row(null))).isNull();
    assertThat(VaultService.revealedGeneration(row(0))).isNull();
  }
}
