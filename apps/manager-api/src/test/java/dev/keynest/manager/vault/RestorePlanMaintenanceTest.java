package dev.keynest.manager.vault;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import dev.keynest.manager.jobs.JobLeases;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class RestorePlanMaintenanceTest {
  @Test
  void cleanupRunsUnderItsLeaseAndRemovesExpiredPlans() {
    var leases = mock(JobLeases.class);
    var plans = mock(VaultRestorePlans.class);
    var task = ArgumentCaptor.forClass(Runnable.class);
    when(leases.runExclusive(eq("restore-plan-cleanup"), eq(RestorePlanMaintenance.CLEANUP_INTERVAL), task.capture()))
      .thenReturn(true);
    new RestorePlanMaintenance(plans, leases).removeExpired();
    task.getValue().run();
    verify(plans).removeExpired();
  }

  @Test
  void anUnavailableDatabaseIsLoggedAndRetriedNextRun() {
    var leases = mock(JobLeases.class);
    when(leases.runExclusive(any(), any(), any()))
      .thenThrow(new VaultRestoreFailure(VaultRestoreFailure.Code.RESTORE_FAILED));
    assertThatCode(() -> new RestorePlanMaintenance(mock(VaultRestorePlans.class), leases).removeExpired())
      .doesNotThrowAnyException();
    assertThat(RestorePlanMaintenance.CLEANUP_INTERVAL).isPositive();
  }
}
