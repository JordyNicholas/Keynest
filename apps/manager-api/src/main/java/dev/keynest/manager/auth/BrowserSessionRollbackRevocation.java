package dev.keynest.manager.auth;

import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Rollback step for browser sessions (#461, #278). Whenever the API starts with {@code keynest.browser-session.enabled}
 * off, it revokes every browser session (their CSRF bindings follow by cascade) and every bootstrap binding before the
 * web server accepts requests. Turning the flag off is therefore the rollback itself: no browser session outlives it
 * or authenticates again if the flag is turned back on. Bearer sessions, accepted-admission quota events and client
 * keys are kept. Only counts are logged.
 */
@Component
@ConditionalOnProperty(name = "keynest.browser-session.enabled", havingValue = "false", matchIfMissing = true)
class BrowserSessionRollbackRevocation implements InitializingBean {
  private static final Logger LOG = LoggerFactory.getLogger(BrowserSessionRollbackRevocation.class);
  private final AuthSessionRepository sessions;
  private final JdbcTemplate jdbc;
  private final TransactionTemplate transactions;
  private final Environment environment;

  // The repository dependency also orders this after Flyway and JPA initialisation.
  BrowserSessionRollbackRevocation(AuthSessionRepository sessions, DataSource source,
    PlatformTransactionManager manager, Environment environment) {
    this.sessions = sessions;
    this.environment = environment;
    this.jdbc = new JdbcTemplate(source);
    this.transactions = new TransactionTemplate(manager);
  }

  @Override
  public void afterPropertiesSet() {
    // The condition matches "false" case-insensitively; only the exact value the startup validator accepts (or no
    // value) revokes, so a value the validator will refuse never revokes first.
    if (!"false".equals(environment.getProperty("keynest.browser-session.enabled", "false")))
      return;
    int[] removed = transactions.execute(
      status -> new int[]{sessions.deleteAllBrowserSessions(), jdbc.update("DELETE FROM browser_csrf_bootstraps")});
    if (removed != null && (removed[0] > 0 || removed[1] > 0))
      LOG.warn("Browser sessions are disabled: revoked {} browser sessions and {} bootstrap bindings.", removed[0],
        removed[1]);
  }
}
