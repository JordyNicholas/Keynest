package dev.keynest.manager.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import dev.keynest.manager.auth.AuthService;
import dev.keynest.manager.auth.AuthenticatedSessionResolver;
import dev.keynest.manager.auth.csrf.BrowserCsrfState;
import dev.keynest.manager.http.ApiPaths;
import dev.keynest.manager.http.ClientIpResolver;
import java.security.SecureRandom;
import java.util.Base64;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/** #413 slice 5: /clear failure paths answer fixed bodies and never expire cookies or touch state on refusal. */
class BrowserClearFailureTest {
  private static final String ORIGIN = "https://keynest.example";
  private final BrowserCsrfState state = mock(BrowserCsrfState.class);
  private final AuthenticatedSessionResolver sessions = mock(AuthenticatedSessionResolver.class);
  private final BrowserLifecycleFilter filter = new BrowserLifecycleFilter(new BrowserHttpAdmission(ORIGIN),
    new BrowserCsrfComponents(state), null, sessions, mock(AuthService.class), mock(ClientIpResolver.class));

  private static String raw() {
    byte[] bytes = new byte[32];
    new SecureRandom().nextBytes(bytes);
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
  }

  private MockHttpServletResponse clear(String... cookies) throws Exception {
    var request = new MockHttpServletRequest("POST", ApiPaths.BROWSER_CLEAR);
    request.addHeader("Origin", ORIGIN);
    request.addHeader("X-Keynest-Browser", "1");
    request.setContentType("application/json");
    request.setContent("{}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
    for (String cookie : cookies)
      request.addHeader("Cookie", cookie);
    var response = new MockHttpServletResponse();
    filter.doFilter(request, response, new MockFilterChain());
    return response;
  }

  @Test
  void databaseFailuresAreAFixed503WithoutExpiringCookies() throws Exception {
    doThrow(new IllegalStateException("synthetic SQL detail")).when(state).removeBootstrap(anyString());
    var bootstrap = clear(BrowserCredentialParser.BOOTSTRAP_COOKIE + "=" + raw());
    assertThat(bootstrap.getStatus()).isEqualTo(503);
    assertThat(bootstrap.getContentAsString()).isEqualTo("{\"error\":\"browser_unavailable\"}");
    assertThat(bootstrap.getHeaders("Set-Cookie")).isEmpty();
    when(sessions.resolve(anyString(), any())).thenThrow(new IllegalStateException("synthetic SQL detail"));
    var session = clear(BrowserCredentialParser.SESSION_COOKIE + "=" + raw());
    assertThat(session.getStatus()).isEqualTo(503);
    assertThat(session.getContentAsString()).isEqualTo("{\"error\":\"browser_unavailable\"}");
    assertThat(session.getHeaders("Set-Cookie")).isEmpty();
  }

  @Test
  void ambiguousCookiesAreRefusedBeforeAnyStateIsTouched() throws Exception {
    String bootstrap = BrowserCredentialParser.BOOTSTRAP_COOKIE + "=";
    String session = BrowserCredentialParser.SESSION_COOKIE + "=";
    for (String[] cookies : new String[][]{{bootstrap + raw(), bootstrap + raw()},
      {bootstrap + raw() + "; " + session + raw()}, {session + "not-base64"}, {session + raw(), session + raw()}}) {
      var refused = clear(cookies);
      assertThat(refused.getStatus()).isEqualTo(400);
      assertThat(refused.getHeaders("Set-Cookie")).isEmpty();
    }
    verifyNoInteractions(state, sessions);
  }
}
