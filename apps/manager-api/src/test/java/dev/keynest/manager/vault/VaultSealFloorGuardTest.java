package dev.keynest.manager.vault;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import dev.keynest.manager.config.KeyringProperties;
import dev.keynest.manager.config.VaultKeyProperties;
import dev.keynest.manager.keyring.VaultFloors;
import org.junit.jupiter.api.Test;

class VaultSealFloorGuardTest {
  private final VaultItemRepository items = mock(VaultItemRepository.class);

  private static VaultFloors floors(VaultKeyProperties properties) {
    return VaultFloors.configured(properties, new KeyringProperties());
  }

  private static VaultKeyProperties floor(VaultKeyProperties.SealWriteFormat floor) {
    var properties = new VaultKeyProperties();
    properties.setSealFormat(VaultKeyProperties.SealWriteFormat.V2);
    properties.setSealFloor(floor);
    return properties;
  }

  @Test
  void theDefaultFloorNeverQueries() {
    assertThatCode(() -> new VaultSealFloorGuard(items, floors(new VaultKeyProperties())).afterPropertiesSet())
      .doesNotThrowAnyException();
    verifyNoInteractions(items);
  }

  @Test
  void aRaisedFloorRefusesStartupWhileRowsArePending() {
    when(items.countSealFloorPending()).thenReturn(3L);
    assertThatThrownBy(
      () -> new VaultSealFloorGuard(items, floors(floor(VaultKeyProperties.SealWriteFormat.V2))).afterPropertiesSet())
      .isInstanceOf(IllegalStateException.class).hasMessageContaining("3 vault items still need the Seal v2 migration");
  }

  @Test
  void anAadFloorWithoutRowsBelowItemAadV2Starts() {
    var properties = floor(VaultKeyProperties.SealWriteFormat.V2);
    properties.setAadFloor(VaultKeyProperties.AadFloor.V2);
    when(items.countSealFloorPending()).thenReturn(0L);
    when(items.countAadFloorPending()).thenReturn(0L);
    assertThatCode(() -> new VaultSealFloorGuard(items, floors(properties)).afterPropertiesSet())
      .doesNotThrowAnyException();
  }

  @Test
  void anAadFloorRefusesStartupWhileRowsAreBelowItemAadV2() {
    var properties = floor(VaultKeyProperties.SealWriteFormat.V2);
    properties.setAadFloor(VaultKeyProperties.AadFloor.V2);
    when(items.countSealFloorPending()).thenReturn(0L);
    when(items.countAadFloorPending()).thenReturn(4L);
    assertThatThrownBy(() -> new VaultSealFloorGuard(items, floors(properties)).afterPropertiesSet())
      .isInstanceOf(IllegalStateException.class)
      .hasMessageContaining("keynest.vault.aad-floor=v2 refused: 4 vault items are still below item AAD v2");
  }

  @Test
  void theSealFloorAloneDoesNotWaitForItemAadV2() {
    when(items.countSealFloorPending()).thenReturn(0L);
    assertThatCode(
      () -> new VaultSealFloorGuard(items, floors(floor(VaultKeyProperties.SealWriteFormat.V2))).afterPropertiesSet())
      .doesNotThrowAnyException();
    verify(items, never()).countAadFloorPending();
  }

  @Test
  void aRaisedFloorStartsOnceNothingIsPending() {
    when(items.countSealFloorPending()).thenReturn(0L);
    assertThatCode(
      () -> new VaultSealFloorGuard(items, floors(floor(VaultKeyProperties.SealWriteFormat.V2))).afterPropertiesSet())
      .doesNotThrowAnyException();
  }
}
