package dev.keynest.manager.security;

import dev.keynest.manager.jobs.JobLeases;
import java.time.Duration;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SecurityEventRetentionTest {
  @Test
  void retentionIsReadAsADurationBetweenOneDayAndTenYears() {
    assertThat(SecurityEventRetention.retention("90d")).isEqualTo(Duration.ofDays(90));
    assertThat(SecurityEventRetention.retention(" PT48H ")).isEqualTo(Duration.ofDays(2));
    for (String invalid : new String[]{"", "ninety", "23h", "3651d", "-1d"})
      assertThatThrownBy(() -> SecurityEventRetention.retention(invalid)).isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("keynest.security-events.retention");
  }

  @Test
  void runsUnderItsLeaseAndNeverThrowsIntoTheScheduler() {
    var store = mock(SecurityEventStore.class);
    var leases = mock(JobLeases.class);
    doAnswer(call -> {
      call.<Runnable>getArgument(2).run();
      return true;
    }).when(leases).runExclusive(eq("security-event-retention"), eq(SecurityEventRetention.INTERVAL), any());
    var retention = new SecurityEventRetention(store, leases, "30d");
    retention.deleteExpired();
    verify(store).deleteOlderThan(Duration.ofDays(30), SecurityEventRetention.BATCHES,
      SecurityEventRetention.BATCH_SIZE);

    when(leases.runExclusive(any(), any(), any())).thenThrow(new IllegalStateException("database-secret-sentinel"));
    assertThatCode(retention::deleteExpired).doesNotThrowAnyException();
  }
}
