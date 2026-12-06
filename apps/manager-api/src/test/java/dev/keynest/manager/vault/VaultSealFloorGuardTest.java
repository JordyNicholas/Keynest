package dev.keynest.manager.vault;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import dev.keynest.manager.config.VaultKeyProperties;
import org.junit.jupiter.api.Test;

class VaultSealFloorGuardTest {
  private final VaultItemRepository items = mock(VaultItemRepository.class);

  private static VaultKeyProperties floor(VaultKeyProperties.SealWriteFormat floor) {
    var properties = new VaultKeyProperties();
    properties.setSealFormat(VaultKeyProperties.SealWriteFormat.V2);
    properties.setSealFloor(floor);
    return properties;
  }

  @Test
  void theDefaultFloorNeverQueries() {
    assertThatCode(() -> new VaultSealFloorGuard(items, new VaultKeyProperties()).afterPropertiesSet())
      .doesNotThrowAnyException();
    verifyNoInteractions(items);
  }

  @Test
  void aRaisedFloorRefusesStartupWhileRowsArePending() {
    when(items.countSealMigrationPending()).thenReturn(3L);
    assertThatThrownBy(
      () -> new VaultSealFloorGuard(items, floor(VaultKeyProperties.SealWriteFormat.V2)).afterPropertiesSet())
      .isInstanceOf(IllegalStateException.class).hasMessageContaining("3 vault items still need the Seal v2 migration");
  }

  @Test
  void aRaisedFloorStartsOnceNothingIsPending() {
    when(items.countSealMigrationPending()).thenReturn(0L);
    assertThatCode(
      () -> new VaultSealFloorGuard(items, floor(VaultKeyProperties.SealWriteFormat.V2)).afterPropertiesSet())
      .doesNotThrowAnyException();
  }
}
