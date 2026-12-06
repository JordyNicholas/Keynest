package dev.keynest.manager.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.keynest.manager.auth.AuthService;
import dev.keynest.manager.auth.AuthenticatedSession;
import dev.keynest.manager.auth.AuthenticatedSessionResolver;
import dev.keynest.manager.auth.PasswordChangeService;
import dev.keynest.manager.auth.SessionRevocationService;
import dev.keynest.manager.http.ApiPaths;
import dev.keynest.manager.http.ClientIpResolver;
import dev.keynest.manager.security.PasswordHashingService;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.server.ResponseStatusException;

/**
 * #440 review: only the password-hashing capacity refusal is reported as {@code browser_password_busy} ("nothing
 * changed"). Every other 503 a password replacement or sign-out-everywhere raises, including one after its commit, stays
 * the uncertain {@code browser_unavailable}, so the client recovers by discovery instead of assuming nothing happened.
 */
class BrowserOwnerLifecycleFailureTest {
  private static final String ORIGIN = "https://keynest.example";
  private static final String NEXT = "Synthetic replacement passphrase!43";
  private final BrowserCsrfComponents csrf = mock(BrowserCsrfComponents.class);
  private final AuthenticatedSessionResolver sessions = mock(AuthenticatedSessionResolver.class);
  private final PasswordChangeService passwords = mock(PasswordChangeService.class);
  private final SessionRevocationService revocations = mock(SessionRevocationService.class);
  private final BrowserLifecycleFilter filter = new BrowserLifecycleFilter(new BrowserHttpAdmission(ORIGIN), csrf, null,
    sessions, mock(AuthService.class), mock(ClientIpResolver.class), passwords, revocations);

  BrowserOwnerLifecycleFailureTest() throws Exception {
    var session = mock(AuthenticatedSession.class);
    when(session.ownerId()).thenReturn(UUID.randomUUID());
    when(sessions.resolve(anyString(), any())).thenReturn(Optional.of(session));
    when(csrf.verify(any(), any(), any())).thenReturn(true);
  }

  private static String raw() {
    byte[] bytes = new byte[32];
    new SecureRandom().nextBytes(bytes);
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
  }

  private MockHttpServletResponse post(String path, String body) throws Exception {
    var request = new MockHttpServletRequest("POST", path);
    request.addHeader("Origin", ORIGIN);
    request.addHeader("X-Keynest-Browser", "1");
    request.addHeader("Cookie", BrowserCredentialParser.SESSION_COOKIE + "=" + raw());
    request.addHeader(BrowserCsrfComponents.HEADER, "synthetic-csrf");
    request.setContentType("application/json");
    request.setContent(body.getBytes(StandardCharsets.UTF_8));
    var response = new MockHttpServletResponse();
    filter.doFilter(request, response, new MockFilterChain());
    return response;
  }

  private MockHttpServletResponse password(RuntimeException failure) throws Exception {
    doThrow(failure).when(passwords).changeBrowser(any(), any(), any(), any());
    return post(ApiPaths.BROWSER_PASSWORD,
      "{\"currentPassword\":\"synthetic current\",\"newPassword\":\"" + NEXT + "\"}");
  }

  private MockHttpServletResponse logoutAll(RuntimeException failure) throws Exception {
    doThrow(failure).when(revocations).revokeAuthenticated(any(), any());
    return post(ApiPaths.BROWSER_LOGOUT_ALL, "{\"currentPassword\":\"synthetic current\"}");
  }

  private static void assertBody(MockHttpServletResponse response, int status, String error) throws Exception {
    assertThat(response.getStatus()).isEqualTo(status);
    assertThat(response.getContentAsString()).isEqualTo("{\"error\":\"" + error + "\"}");
    assertThat(response.getHeaders("Set-Cookie")).isEmpty();
  }

  @Test
  void onlyTheHashingCapacityRefusalIsBusy() throws Exception {
    var busy = new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, PasswordHashingService.BUSY_REASON);
    assertBody(password(busy), 503, "browser_password_busy");
    assertBody(logoutAll(busy), 503, "browser_password_busy");
  }

  @Test
  void wrappedFailuresThatMayFollowACommitStayUncertain() throws Exception {
    // The services wrap any failure, including commit-time and post-commit ones, in these 503s.
    assertBody(
      password(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "password replacement unavailable")), 503,
      "browser_unavailable");
    assertBody(logoutAll(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "session revocation unavailable")),
      503, "browser_unavailable");
    assertBody(password(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE)), 503, "browser_unavailable");
    assertBody(password(new IllegalStateException("synthetic commit failure")), 503, "browser_unavailable");
    assertBody(logoutAll(new IllegalStateException("synthetic commit failure")), 503, "browser_unavailable");
  }

  @Test
  void aFailedPasswordProofKeepsItsOwnBody() throws Exception {
    var wrong = new ResponseStatusException(HttpStatus.FORBIDDEN, "password verification failed");
    assertBody(password(wrong), 403, "browser_password_incorrect");
    assertBody(logoutAll(wrong), 403, "browser_password_incorrect");
  }
}
