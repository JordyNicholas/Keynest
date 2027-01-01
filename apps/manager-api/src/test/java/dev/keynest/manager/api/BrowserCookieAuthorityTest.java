package dev.keynest.manager.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import dev.keynest.manager.auth.AuthService;
import dev.keynest.manager.auth.AuthenticatedSessionResolver;
import dev.keynest.manager.http.ApiPaths;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/** #413 slice 3: header-level refusals and the fixed store-failure answer of the cookie authority. */
class BrowserCookieAuthorityTest {
  private static final String ORIGIN = "https://keynest.example";
  private final BrowserCsrfComponents csrf = mock(BrowserCsrfComponents.class);
  private final AuthenticatedSessionResolver sessions = mock(AuthenticatedSessionResolver.class);
  private final AuthService accounts = mock(AuthService.class);
  private final BrowserCookieAuthority authority = new BrowserCookieAuthority(ORIGIN, csrf, sessions, accounts);

  private static MockHttpServletRequest read() {
    var request = new MockHttpServletRequest("GET", ApiPaths.VAULT_ITEMS);
    request.addHeader("Cookie", BrowserCredentialParser.SESSION_COOKIE + "=" + "A".repeat(43));
    request.addHeader(BrowserCsrfComponents.HEADER, "synthetic-csrf");
    return request;
  }

  @Test
  void duplicatedOriginOrFetchMetadataIsRefusedBeforeAnyLookup() throws Exception {
    for (String header : new String[]{"Origin", "Sec-Fetch-Site", "Sec-Fetch-Mode", "Sec-Fetch-Dest"}) {
      var request = read();
      String value = switch (header) {
        case "Origin" -> ORIGIN;
        case "Sec-Fetch-Site" -> "same-origin";
        case "Sec-Fetch-Mode" -> "cors";
        default -> "empty";
      };
      request.addHeader(header, value);
      request.addHeader(header, value);
      var response = new MockHttpServletResponse();
      var result = authority.authenticate(request, response);
      assertThat(result.outcome()).as(header).isEqualTo(BrowserCookieAuthority.Outcome.REFUSED);
      assertThat(response.getStatus()).as(header).isEqualTo(403);
      assertThat(response.getContentAsString()).isEqualTo("{\"error\":\"browser_request_forbidden\"}");
      assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
    }
    verifyNoInteractions(sessions, csrf, accounts);
  }

  @Test
  void storeFailureIsAFixed503WithoutDiagnostics() throws Exception {
    when(sessions.resolve(any(), any())).thenThrow(new IllegalStateException("synthetic SQL detail digest=abc"));
    var response = new MockHttpServletResponse();
    var result = authority.authenticate(read(), response);
    assertThat(result.outcome()).isEqualTo(BrowserCookieAuthority.Outcome.REFUSED);
    assertThat(response.getStatus()).isEqualTo(503);
    assertThat(response.getContentAsString()).isEqualTo("{\"error\":\"browser_unavailable\"}");
    assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
  }

  /** #413 slice 6: a store failure on a write or an optional-owner tool is the same fixed 503, never anonymous. */
  @Test
  void storeFailureOnWritesAndPolicyToolsNeverReachesTheHandler() throws Exception {
    when(sessions.resolve(any(), any())).thenThrow(new IllegalStateException("synthetic SQL detail digest=abc"));
    var filter = new CentralAuthenticationFilter(accounts, new RouteAccessCatalog(), authority, null);
    String item = ApiPaths.VAULT_ITEMS + "/" + java.util.UUID.randomUUID();
    for (String[] route : new String[][]{{"POST", ApiPaths.VAULT_ITEMS}, {"PUT", item}, {"DELETE", item},
      {"GET", ApiPaths.TOOLS_POLICY}, {"POST", ApiPaths.TOOLS_VALIDATE}, {"POST", ApiPaths.TOOLS_GENERATE}}) {
      var request = new MockHttpServletRequest(route[0], route[1]);
      request.addHeader("Origin", ORIGIN);
      request.addHeader("Cookie", BrowserCredentialParser.SESSION_COOKIE + "=" + "A".repeat(43));
      request.addHeader(BrowserCsrfComponents.HEADER, "synthetic-csrf");
      var response = new MockHttpServletResponse();
      filter.doFilter(request, response, (req, res) -> {
        throw new AssertionError("handler reached after a store failure: " + route[0] + " " + route[1]);
      });
      assertThat(response.getStatus()).as(route[0] + " " + route[1]).isEqualTo(503);
      assertThat(response.getContentAsString()).isEqualTo("{\"error\":\"browser_unavailable\"}");
      assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
    }
  }

  /** ADR-0033 §2: a failure while keeping the session alive is the same fixed 503; an expired one is no credential. */
  @Test
  void extendingTheSessionFailsClosed() throws Exception {
    var session = org.mockito.Mockito.mock(dev.keynest.manager.auth.AuthenticatedSession.class);
    var owner = org.mockito.Mockito.mock(dev.keynest.manager.auth.UserAccount.class);
    when(session.ownerId()).thenReturn(java.util.UUID.randomUUID());
    when(sessions.resolve(any(), any())).thenReturn(java.util.Optional.of(session));
    when(csrf.verify(any(), any(), any())).thenReturn(true);
    when(owner.isActivationEligible()).thenReturn(true);
    when(accounts.account(any())).thenReturn(java.util.Optional.of(owner));
    when(sessions.extend(session)).thenThrow(new IllegalStateException("synthetic SQL detail digest=abc"));
    var response = new MockHttpServletResponse();
    var result = authority.authenticate(read(), response);
    assertThat(result.outcome()).isEqualTo(BrowserCookieAuthority.Outcome.REFUSED);
    assertThat(response.getStatus()).isEqualTo(503);
    assertThat(response.getContentAsString()).isEqualTo("{\"error\":\"browser_unavailable\"}");

    org.mockito.Mockito.reset(sessions);
    when(sessions.resolve(any(), any())).thenReturn(java.util.Optional.of(session));
    when(sessions.extend(session)).thenReturn(false);
    assertThat(authority.authenticate(read(), new MockHttpServletResponse()).outcome())
      .isEqualTo(BrowserCookieAuthority.Outcome.NONE);
  }
}
