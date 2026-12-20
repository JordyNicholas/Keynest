package dev.keynest.manager.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import dev.keynest.manager.auth.AuthService;
import dev.keynest.manager.auth.AuthenticatedSession;
import dev.keynest.manager.auth.RequestOwner;
import dev.keynest.manager.auth.SessionTransport;
import dev.keynest.manager.auth.UserAccount;
import dev.keynest.manager.http.ApiPaths;
import dev.keynest.manager.vault.VaultController;
import dev.keynest.manager.vault.VaultService;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.HandlerMapping;

/** #413 slice 3: the second line accepts a missing Authorization only for a cookie owner on an eligible route. */
class CentralAuthenticationInterceptorTest {
  private final AuthService auth = mock(AuthService.class);
  private final CentralAuthenticationInterceptor interceptor = new CentralAuthenticationInterceptor(auth,
    new RouteAccessCatalog());
  private final VaultController controller = new VaultController(mock(VaultService.class),
    mock(dev.keynest.manager.auth.RevealBudget.class));

  private HandlerMethod handler(String name) {
    for (var method : VaultController.class.getDeclaredMethods())
      if (method.getName().equals(name))
        return new HandlerMethod(controller, method);
    throw new AssertionError(name);
  }

  private MockHttpServletRequest checked(String verb, String path, String pattern, SessionTransport transport) {
    var request = new MockHttpServletRequest(verb, path);
    request.setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, pattern);
    request.setAttribute(CentralAuthenticationFilter.CHECKED, Boolean.TRUE);
    if (transport != null) {
      var owner = mock(UserAccount.class);
      var id = UUID.randomUUID();
      org.mockito.Mockito.when(owner.getId()).thenReturn(id);
      AuthenticatedSession session = null;
      if (transport == SessionTransport.BROWSER_COOKIE) {
        session = mock(AuthenticatedSession.class);
        org.mockito.Mockito.when(session.transport()).thenReturn(SessionTransport.BROWSER_COOKIE);
        org.mockito.Mockito.when(session.ownerId()).thenReturn(id);
      }
      RequestOwner.set(request, owner, transport, session);
    }
    return request;
  }

  @Test
  void cookieOwnerPassesOnlyOnTheExactEligibleRoute() throws Exception {
    String item = ApiPaths.VAULT_ITEMS + "/" + UUID.randomUUID();
    assertThat(interceptor.preHandle(
      checked("POST", item + "/reveal", ApiPaths.VAULT_ITEMS + "/{id}/reveal", SessionTransport.BROWSER_COOKIE),
      new MockHttpServletResponse(), handler("reveal"))).isTrue();
    assertThat(
      interceptor.preHandle(checked("GET", ApiPaths.VAULT_ITEMS, ApiPaths.VAULT_ITEMS, SessionTransport.BROWSER_COOKIE),
        new MockHttpServletResponse(), handler("list")))
      .isTrue();

    // #413 slice 6: item writes accept the cookie owner on their exact routes.
    for (String[] write : new String[][]{{"PUT", item, ApiPaths.VAULT_ITEMS + "/{id}", "update"},
      {"DELETE", item, ApiPaths.VAULT_ITEMS + "/{id}", "delete"},
      {"POST", ApiPaths.VAULT_ITEMS, ApiPaths.VAULT_ITEMS, "create"}})
      assertThat(interceptor.preHandle(checked(write[0], write[1], write[2], SessionTransport.BROWSER_COOKIE),
        new MockHttpServletResponse(), handler(write[3]))).as(write[3]).isTrue();

    // A cookie owner on a bearer-only route, a bearer marker without the header, or no owner at all: denied.
    // Logout-all stays bearer-only (its /auth path also refuses cookies before authentication).
    var revocations = new SessionRevocationController(mock(dev.keynest.manager.auth.SessionRevocationService.class));
    HandlerMethod revoke = null;
    for (var method : SessionRevocationController.class.getDeclaredMethods())
      if (method.getName().equals("revoke"))
        revoke = new HandlerMethod(revocations, method);
    var logoutAll = revoke;
    assertThatThrownBy(() -> interceptor.preHandle(
      checked("POST", ApiPaths.AUTH_LOGOUT_ALL, ApiPaths.AUTH_LOGOUT_ALL, SessionTransport.BROWSER_COOKIE),
      new MockHttpServletResponse(), logoutAll)).isInstanceOf(ResponseStatusException.class)
      .hasMessageContaining("401");
    for (var transport : new SessionTransport[]{SessionTransport.BEARER, null})
      assertThatThrownBy(
        () -> interceptor.preHandle(checked("GET", ApiPaths.VAULT_ITEMS, ApiPaths.VAULT_ITEMS, transport),
          new MockHttpServletResponse(), handler("list")))
        .isInstanceOf(ResponseStatusException.class).hasMessageContaining("401");
    // Without the filter's marker a cookie owner attribute alone is never enough.
    var unmarked = checked("GET", ApiPaths.VAULT_ITEMS, ApiPaths.VAULT_ITEMS, SessionTransport.BROWSER_COOKIE);
    unmarked.removeAttribute(CentralAuthenticationFilter.CHECKED);
    assertThatThrownBy(() -> interceptor.preHandle(unmarked, new MockHttpServletResponse(), handler("list")))
      .isInstanceOf(ResponseStatusException.class).hasMessageContaining("401");
    verifyNoInteractions(auth);
  }
}
