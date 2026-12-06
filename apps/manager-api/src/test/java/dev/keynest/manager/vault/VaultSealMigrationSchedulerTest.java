package dev.keynest.manager.vault;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;

class VaultSealMigrationSchedulerTest {
  @Test
  void runsOnlyWhenTheOperatorEnabledIt() {
    var condition = VaultSealMigrationScheduler.class.getAnnotation(ConditionalOnProperty.class);
    assertThat(condition.name()).containsExactly("keynest.vault.seal-migration.enabled");
    assertThat(condition.havingValue()).isEqualTo("true");
    assertThat(condition.matchIfMissing()).isFalse();
  }

  @Test
  void aFailedBatchIsContainedForTheNextTick() {
    var migration = mock(VaultSealMigration.class);
    when(migration.runBatch()).thenThrow(new IllegalStateException("synthetic database outage"));
    assertThatCode(() -> new VaultSealMigrationScheduler(migration).tick()).doesNotThrowAnyException();
    verify(migration).runBatch();
  }
}
