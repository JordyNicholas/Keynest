package dev.keynest.manager.auth.csrf;

import dev.keynest.manager.testing.DirectJobLeases;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Method;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.annotation.Scheduled;

import static org.assertj.core.api.Assertions.assertThat;

/** #413 slice 5: one bounded batch per run; a failure never escapes or reveals detail. */
class BrowserCsrfMaintenanceTest {
  @Test
  void runsOneBoundedBatchAndSurvivesFailures() {
    var state = mock(BrowserCsrfState.class);
    when(state.cleanBatch()).thenReturn(200).thenThrow(new IllegalStateException("synthetic"));
    var maintenance = new BrowserCsrfMaintenance(state, DirectJobLeases.alwaysHeld(), "PT30S");
    maintenance.clean();
    maintenance.clean();
    verify(state, times(2)).cleanBatch();
  }

  @Test
  void isScheduledEveryThirtySecondsByDefault() throws NoSuchMethodException {
    Method clean = BrowserCsrfMaintenance.class.getDeclaredMethod("clean");
    Scheduled schedule = clean.getAnnotation(Scheduled.class);
    assertThat(schedule.fixedDelayString()).isEqualTo("${keynest.browser-session.maintenance-delay:PT30S}");
    assertThat(schedule.initialDelayString()).isEqualTo("${keynest.browser-session.maintenance-delay:PT30S}");
  }
}
