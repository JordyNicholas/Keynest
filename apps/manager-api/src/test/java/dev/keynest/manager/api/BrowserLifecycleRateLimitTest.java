package dev.keynest.manager.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import dev.keynest.manager.http.ApiPaths;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * #441: the two owner lifecycle routes added by #440 are counted by {@link RateLimitFilter} through
 * {@link ApiPaths#RATE_LIMITED_POSTS} with browser sessions enabled. The limiter runs before the browser lifecycle
 * filter, so refused requests count too, each route has its own window, and the context path shares the same window.
 */
@SpringBootTest(properties = {"keynest.rate-limit.enabled=true", "keynest.rate-limit.limit=3",
  "keynest.rate-limit.window-seconds=60", "keynest.browser-session.enabled=true",
  "keynest.browser-session.origin=https://keynest.example"})
@TestPropertySource(properties = "spring.datasource.url=jdbc:h2:mem:browser-rate-limit;MODE=PostgreSQL;DB_CLOSE_DELAY=-1")
@AutoConfigureMockMvc
class BrowserLifecycleRateLimitTest {
  private static final String ORIGIN = "https://keynest.example";

  @Autowired
  MockMvc http;

  private MockHttpServletResponse send(MockHttpServletRequestBuilder request, String client) throws Exception {
    return http.perform(request.header("Origin", ORIGIN).header("X-Keynest-Browser", "1")
      .contentType("application/json").content("{\"currentPassword\":\"synthetic current\"}").with(served -> {
        served.setScheme("https");
        served.setSecure(true);
        served.setServerName("keynest.example");
        served.setServerPort(443);
        served.setRemoteAddr(client);
        return served;
      })).andReturn().getResponse();
  }

  @Test
  void logoutAllAndPasswordAreEachLimitedPerClient() throws Exception {
    String[][] routes = {{ApiPaths.BROWSER_LOGOUT_ALL, "10.78.0.1"}, {ApiPaths.BROWSER_PASSWORD, "10.78.0.2"}};
    for (String[] route : routes) {
      String path = route[0], client = route[1];
      for (int index = 0; index < 3; index++) {
        var refused = send(post(path), client);
        assertThat(refused.getStatus()).as(path + " #" + index).isNotEqualTo(429);
        assertThat(refused.getHeader("Cache-Control")).as(path + " #" + index).isEqualTo("no-store");
      }
      var limited = send(post("/keynest" + path).contextPath("/keynest"), client);
      assertThat(limited.getStatus()).as(path + " under a context path").isEqualTo(429);
      assertThat(limited.getHeader("Retry-After")).as(path).isEqualTo("60");
      assertThat(limited.getContentAsString()).as(path).isEqualTo("{\"error\":\"rate_limit_exceeded\"}");
      assertThat(limited.getHeaders("Set-Cookie")).as(path).isEmpty();
      assertThat(send(post(path), client).getStatus()).as(path).isEqualTo(429);
      // Another client keeps its own window on the same route.
      assertThat(send(post(path), client.replace("10.78.0.", "10.78.1.")).getStatus()).as(path + " other client")
        .isNotEqualTo(429);
    }
    // The two routes do not share a window: the password client has not touched sign-out of every device yet.
    assertThat(send(post(ApiPaths.BROWSER_LOGOUT_ALL), "10.78.0.2").getStatus()).isNotEqualTo(429);
  }
}
