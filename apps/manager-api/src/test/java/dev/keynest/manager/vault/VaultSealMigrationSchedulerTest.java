package dev.keynest.manager.vault;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class VaultSealMigrationSchedulerTest {
  private final ApplicationContextRunner runner = new ApplicationContextRunner()
    .withBean(VaultSealMigration.class, () -> mock(VaultSealMigration.class))
    .withUserConfiguration(VaultSealMigrationScheduler.class)
    .withPropertyValues("keynest.vault.seal-migration.interval-millis=3600000");

  @Test
  void runsOnlyWhenTheOperatorEnabledTheSealOrTheKeyringMigration() {
    runner.run(context -> assertThat(context).doesNotHaveBean(VaultSealMigrationScheduler.class));
    runner.withPropertyValues("keynest.vault.seal-migration.enabled=false", "keynest.keyring.migration.enabled=false")
      .run(context -> assertThat(context).doesNotHaveBean(VaultSealMigrationScheduler.class));
    runner.withPropertyValues("keynest.vault.seal-migration.enabled=true")
      .run(context -> assertThat(context).hasSingleBean(VaultSealMigrationScheduler.class));
    runner.withPropertyValues("keynest.keyring.migration.enabled=true")
      .run(context -> assertThat(context).hasSingleBean(VaultSealMigrationScheduler.class));
  }

  @Test
  void aFailedBatchIsContainedForTheNextTick() {
    var migration = mock(VaultSealMigration.class);
    when(migration.runBatch()).thenThrow(new IllegalStateException("synthetic database outage"));
    assertThatCode(() -> new VaultSealMigrationScheduler(migration).tick()).doesNotThrowAnyException();
    verify(migration).runBatch();
  }
}
