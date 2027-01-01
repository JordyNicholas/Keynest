package dev.keynest.manager.api;

import static org.assertj.core.api.Assertions.assertThat;

import dev.keynest.manager.http.ApiPaths;
import dev.keynest.manager.runtoken.RunTokenTestAccess;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;

/** ADR-0043 §5: with the switch off, which is the default, no token is made or works, and tokens can still be ended. */
@SpringBootTest(properties = {"keynest.rate-limit.enabled=false", "keynest.browser-session.enabled=true",
  "keynest.browser-session.origin=https://keynest.example",
  "spring.datasource.url=jdbc:h2:mem:run-token-switch-off;MODE=PostgreSQL;DB_CLOSE_DELAY=-1"})
@AutoConfigureMockMvc
class RunTokenSwitchOffHttpIntegrationTest extends RunTokenHttpSupport {
  @Autowired
  ApplicationContext context;

  @Test
  void tokensOnlyListAndRevoke() throws Exception {
    Owner owner = owner();
    Signed browser = browserSignInPasswordOnly(owner.email());
    var made = RunTokenTestAccess.issue(context, owner.id(), "Made before");
    for (String token : new String[]{made.token(), "keynest_run_" + "a".repeat(43), "not-a-token"}) {
      var answer = run(token);
      assertThat(answer.getStatus()).isEqualTo(404);
      assertThat(error(answer)).isEqualTo("RUN_TOKENS_DISABLED");
    }
    var refused = make(browser, wanted("A", UUID.randomUUID()));
    assertThat(refused.getStatus()).isEqualTo(404);
    assertThat(error(refused)).isEqualTo("RUN_TOKENS_DISABLED");
    assertThat(tokens(browser).path("available").asBoolean()).isFalse();
    assertThat(tokens(browser).path("tokens").get(0).path("name").asText()).isEqualTo("Made before");
    assertThat(send(browserPost(revoke(made.listed().tokenId()), browser, json())).getStatus()).isEqualTo(200);
    assertThat(rows(owner)).isZero();
    assertThat(send(browserGet(ApiPaths.ACCOUNT_RUN_TOKENS, browser)).getHeader("Cache-Control")).contains("no-store");
  }
}
