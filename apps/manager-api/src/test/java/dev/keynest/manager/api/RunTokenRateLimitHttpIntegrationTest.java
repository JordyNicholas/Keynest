package dev.keynest.manager.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;

/**
 * ADR-0043 §4: a token has the route's limit for itself too, whatever addresses its uses come from, and works only while
 * its owner may sign in.
 */
@SpringBootTest(properties = {"keynest.rate-limit.limit=6", "keynest.browser-session.enabled=true",
  "keynest.browser-session.origin=https://keynest.example", "keynest.run-tokens.enabled=true",
  "spring.datasource.url=jdbc:h2:mem:run-token-rate-limit;MODE=PostgreSQL;DB_CLOSE_DELAY=-1"})
@AutoConfigureMockMvc
class RunTokenRateLimitHttpIntegrationTest extends RunTokenHttpSupport {
  @Test
  void aTokenIsCountedAcrossAddressesAndAnUnknownOneOnlyPerAddress() throws Exception {
    Owner owner = owner();
    Signed browser = browserSignInPasswordOnly(owner.email());
    UUID item = item(browser, "A", SECRET, null);
    Made made = made(browser, wanted("A", item));
    Made other = made(browser, wanted("A", item));
    for (int i = 0; i < 6; i++) {
      client = "10.82.0." + (i + 1);
      assertThat(run(made.token()).getStatus()).isEqualTo(200);
    }
    client = "10.82.0.100";
    var limited = run(made.token());
    assertThat(limited.getStatus()).isEqualTo(429);
    assertThat(error(limited)).isEqualTo("RUN_RATE_LIMITED");
    assertThat(limited.getHeader("Retry-After")).isEqualTo("60");
    assertThat(run(other.token()).getStatus()).isEqualTo(200);
    int windows = windows();
    client = "10.82.0.101";
    for (int i = 0; i < 6; i++)
      assertThat(run("keynest_run_" + String.valueOf((char) ('a' + i)).repeat(43)).getStatus()).isEqualTo(401);
    assertThat(run("keynest_run_" + "z".repeat(43)).getStatus()).as("the address's own limit").isEqualTo(429);
    assertThat(windows()).as("made-up tokens add no count of their own").isEqualTo(windows + 1);
  }

  /** The database refuses such an account by itself; without that rule, the use still does. */
  @Test
  void anAccountThatMayNotSignInHasNoWorkingToken() throws Exception {
    Owner owner = owner();
    Signed browser = browserSignInPasswordOnly(owner.email());
    Made made = made(browser, wanted("A", item(browser, "A", SECRET, null)));
    assertThat(run(made.token()).getStatus()).isEqualTo(200);
    jdbc.execute("ALTER TABLE users DROP CONSTRAINT ck_users_activation_eligible");
    jdbc.update("UPDATE users SET legacy_access_granted = FALSE, email_verified_at = NULL WHERE id = ?", owner.id());
    assertThat(run(made.token()).getStatus()).isEqualTo(401);
  }

  private int windows() {
    return jdbc.queryForObject("SELECT COUNT(*) FROM rate_limit_windows", Integer.class);
  }
}
