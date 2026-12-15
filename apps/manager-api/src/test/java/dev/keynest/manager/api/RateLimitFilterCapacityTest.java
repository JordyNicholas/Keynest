package dev.keynest.manager.api;

import dev.keynest.manager.http.ApiPaths;
import dev.keynest.manager.http.ClientIpResolver;
import dev.keynest.manager.config.RateLimitProperties;
import dev.keynest.manager.keyring.LimitsKeys;
import dev.keynest.manager.limits.LimitsFixture;
import dev.keynest.manager.limits.RateLimitWindows;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;

class RateLimitFilterCapacityTest {

  @Test
  void clientLimiterAloneDoesNotShareAttemptsAcrossDifferentPeers() throws Exception {
    RateLimitProperties properties = new RateLimitProperties();
    properties.setLimit(1);
    RateLimitFilter filter = filter(properties);
    assertThat(invoke(filter, ApiPaths.AUTH_LOGIN, "198.51.100.1").getStatus()).isEqualTo(200);
    assertThat(invoke(filter, ApiPaths.AUTH_LOGIN, "198.51.100.2").getStatus()).isEqualTo(200);
    assertThat(invoke(filter, ApiPaths.AUTH_LOGIN, "198.51.100.1").getStatus()).isEqualTo(429);
  }

  @Test
  void failsClosedWhenActiveIdentityCapacityIsExhausted() throws Exception {
    RateLimitProperties properties = new RateLimitProperties();
    properties.setLimit(100);
    properties.setWindowSeconds(60);
    properties.setMaxEntries(1);
    RateLimitWindows windows = LimitsFixture.windows(properties, LimitsKeys.random());
    RateLimitFilter filter = new RateLimitFilter(properties, new ClientIpResolver(properties), windows);

    MockHttpServletResponse firstResponse = invoke(filter, ApiPaths.AUTH_LOGIN, "198.51.100.1");
    windows.refreshCount();
    MockHttpServletResponse secondResponse = invoke(filter, ApiPaths.AUTH_LOGIN, "198.51.100.2");

    assertThat(firstResponse.getStatus()).isEqualTo(200);
    assertThat(secondResponse.getStatus()).isEqualTo(429);
    assertThat(secondResponse.getHeader("Retry-After")).isEqualTo("60");
    assertThat(secondResponse.getContentAsString()).isEqualTo("{\"error\":\"rate_limit_exceeded\"}");
  }

  @Test
  void passwordToolsLimitEachRouteIndependently() throws Exception {
    RateLimitProperties properties = new RateLimitProperties();
    properties.setLimit(1);
    RateLimitFilter filter = filter(properties);

    String client = "198.51.100.1";
    for (String path : new String[]{ApiPaths.TOOLS_HASH_PASSWORD, ApiPaths.TOOLS_VERIFY_PASSWORD}) {
      assertThat(invoke(filter, path, client).getStatus()).isEqualTo(200);
      MockHttpServletResponse limited = invoke(filter, path, client);
      assertThat(limited.getStatus()).isEqualTo(429);
      assertThat(limited.getHeader("Retry-After")).isEqualTo("60");
    }
  }

  @Test
  void refusesWithServiceUnavailableWhenTheLimitsCannotBeChecked() throws Exception {
    RateLimitProperties properties = new RateLimitProperties();
    RateLimitFilter filter = new RateLimitFilter(properties, new ClientIpResolver(properties),
      LimitsFixture.unavailable(properties, LimitsKeys.random()));

    MockHttpServletResponse response = invoke(filter, ApiPaths.AUTH_LOGIN, "198.51.100.1");

    assertThat(response.getStatus()).isEqualTo(503);
    assertThat(response.getHeader("Retry-After")).isEqualTo("1");
    assertThat(response.getContentAsString()).isEqualTo("{\"error\":\"rate_limit_unavailable\"}");
    assertThat(invoke(filter, ApiPaths.TOOLS_GENERATE, "198.51.100.1").getStatus()).isEqualTo(200);
  }

  private static RateLimitFilter filter(RateLimitProperties properties) {
    return new RateLimitFilter(properties, new ClientIpResolver(properties),
      LimitsFixture.windows(properties, LimitsKeys.random()));
  }

  private static MockHttpServletResponse invoke(RateLimitFilter filter, String path, String remoteAddress)
    throws Exception {
    MockHttpServletRequest request = new MockHttpServletRequest("POST", path);
    request.setRemoteAddr(remoteAddress);
    MockHttpServletResponse response = new MockHttpServletResponse();
    filter.doFilter(request, response, new MockFilterChain());
    return response;
  }
}
