package dev.keynest.manager.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import dev.keynest.manager.config.BrowserSessionProperties;
import dev.keynest.manager.http.ApiPaths;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** #413 slice 5 rollback: issuance off, origin kept, so only the clear route is served. */
@SpringBootTest(properties = {"keynest.rate-limit.enabled=false", "keynest.browser-session.enabled=false",
  "keynest.browser-session.origin=https://keynest.example"})
@AutoConfigureMockMvc
class BrowserClearOnlyHttpIntegrationTest {
  @Autowired
  MockMvc http;
  @Autowired
  ApplicationContext context;

  private MockHttpServletResponse send(MockHttpServletRequestBuilder request) throws Exception {
    return http.perform(request.header("Origin", "https://keynest.example").header("X-Keynest-Browser", "1")
      .contentType("application/json").content("{}").with(served -> {
        served.setScheme("https");
        served.setSecure(true);
        served.setServerName("keynest.example");
        served.setServerPort(443);
        return served;
      })).andReturn().getResponse();
  }

  @Test
  void onlyClearIsServedAndNothingIsIssued() throws Exception {
    assertThat(context.getBeansOfType(BrowserSessionConfiguration.class)).isEmpty();
    assertThat(context.getBeansOfType(BrowserCookieAuthority.class)).isEmpty();
    var cleared = send(
      post(ApiPaths.BROWSER_CLEAR).header("Cookie", BrowserCredentialParser.BOOTSTRAP_COOKIE + "=" + "A".repeat(43)));
    assertThat(cleared.getStatus()).isEqualTo(204);
    assertThat(cleared.getHeaders("Set-Cookie")).hasSize(2)
      .allSatisfy(header -> assertThat(header).contains("Max-Age=0", "Path=/", "Secure", "HttpOnly"));
    var unknown = send(post(ApiPaths.API_V1 + "/not-a-route"));
    for (String path : List.of(ApiPaths.BROWSER_BOOTSTRAP, ApiPaths.BROWSER_LOGIN, ApiPaths.BROWSER_LOGOUT)) {
      var response = send(post(path));
      assertThat(response.getStatus()).as(path).isEqualTo(unknown.getStatus());
      assertThat(response.getHeaders("Set-Cookie")).as(path).isEmpty();
    }
    var foreign = http.perform(post(ApiPaths.BROWSER_CLEAR).header("Origin", "https://other.example")
      .header("X-Keynest-Browser", "1").contentType("application/json").content("{}")).andReturn().getResponse();
    assertThat(foreign.getStatus()).isEqualTo(403);
  }

  @Test
  void aConfiguredOriginMustStillBeCanonical() {
    var properties = new BrowserSessionProperties();
    properties.setOrigin("http://keynest.example");
    assertThatThrownBy(() -> new BrowserClearOnlyConfiguration().browserClearOnly(properties, null, null, null, null))
      .isInstanceOf(IllegalStateException.class).hasMessageContaining("canonical HTTPS origin").hasNoCause();
  }
}
