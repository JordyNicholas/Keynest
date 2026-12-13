package dev.keynest.manager.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import dev.keynest.manager.http.ApiPaths;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.test.web.servlet.MockMvc;

/**
 * D20 (T02): with the flag left at its {@code auto} default, setting the origin alone turns browser sessions on. The
 * flag-off startup revocation and the rollback-only clear route are then absent, as with an explicit {@code true}.
 */
@SpringBootTest(properties = {"keynest.rate-limit.enabled=false",
  "keynest.browser-session.origin=https://keynest.example",
  "spring.datasource.url=jdbc:h2:mem:browser-auto-mode;MODE=PostgreSQL;DB_CLOSE_DELAY=-1"})
@AutoConfigureMockMvc
class BrowserSessionAutoModeTest {
  @Autowired
  MockMvc http;
  @Autowired
  ApplicationContext context;

  @Test
  void originAloneTurnsBrowserSessionsOn() throws Exception {
    assertThat(context.getEnvironment().getProperty("keynest.browser-session.enabled")).isEqualTo("true");
    assertThat(context.getBeansOfType(BrowserSessionConfiguration.class)).hasSize(1);
    assertThat(context.getBeansOfType(BrowserClearOnlyConfiguration.class)).isEmpty();
    assertThat(context.getBeanNamesForType(Class.forName("dev.keynest.manager.auth.BrowserSessionRollbackRevocation")))
      .isEmpty();
    var boot = http.perform(post(ApiPaths.BROWSER_BOOTSTRAP).header("Origin", "https://keynest.example")
      .header("X-Keynest-Browser", "1").contentType("application/json").content("{}").with(served -> {
        served.setScheme("https");
        served.setSecure(true);
        served.setServerName("keynest.example");
        served.setServerPort(443);
        served.setRemoteAddr("10.78.0.1");
        return served;
      })).andReturn().getResponse();
    assertThat(boot.getStatus()).isEqualTo(200);
    assertThat(boot.getHeaders("Set-Cookie")).anyMatch(cookie -> cookie.startsWith("__Host-keynest-bootstrap="));
    assertThat(boot.getHeader("Cache-Control")).isEqualTo("no-store");
  }
}
