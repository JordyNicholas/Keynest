package dev.keynest.manager.auth.csrf;

import java.time.Clock;
import javax.sql.DataSource;
import org.springframework.transaction.PlatformTransactionManager;

/** Test-classpath-only capacity fixture; production defaults and bean wiring stay unchanged. */
public final class ReplacementCsrfFixture {
  private ReplacementCsrfFixture() {
  }
  public static BrowserCsrfState oneSession(DataSource source, PlatformTransactionManager manager, Clock clock) {
    return new BrowserCsrfState(source, manager, clock, new BrowserCsrfState.Limits(16, 1, 32, 64, 10, 120, 200));
  }
}
