package dev.keynest.manager.testing;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.keynest.manager.jobs.JobLeases;

/** Job leases for scheduler unit tests: every claim succeeds and the job runs at once. */
public final class DirectJobLeases {
  private DirectJobLeases() {
  }

  public static JobLeases alwaysHeld() {
    JobLeases leases = mock(JobLeases.class);
    when(leases.runExclusive(anyString(), any(), any())).thenAnswer(call -> {
      call.<Runnable>getArgument(2).run();
      return true;
    });
    return leases;
  }
}
