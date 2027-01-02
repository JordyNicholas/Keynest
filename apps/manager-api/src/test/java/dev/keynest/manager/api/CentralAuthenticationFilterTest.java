package dev.keynest.manager.api;

import dev.keynest.manager.http.ApiPaths;
import dev.keynest.manager.auth.AuthService;
import jakarta.servlet.DispatcherType;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.server.ResponseStatusException;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class CentralAuthenticationFilterTest {
  private final AuthService auth = mock(AuthService.class);
  private final CentralAuthenticationFilter filter = new CentralAuthenticationFilter(auth, new RouteAccessCatalog());

  @Test
  void cookieAuthorityIsOfferedOnlyForVaultItemsExportRestoreAndThePolicyTools() {
    var catalog = new RouteAccessCatalog();
    String item = ApiPaths.VAULT_ITEMS + "/" + java.util.UUID.randomUUID();
    for (String[] allowed : new String[][]{{"GET", ApiPaths.VAULT_ITEMS}, {"HEAD", ApiPaths.VAULT_ITEMS}, {"GET", item},
      {"POST", item + "/reveal"}, {"GET", ApiPaths.VAULT_OVERVIEW}, {"POST", ApiPaths.VAULT_SEARCH},
      {"POST", ApiPaths.VAULT_ITEMS}, {"PUT", item}, {"DELETE", item}, {"GET", ApiPaths.TOOLS_POLICY},
      {"POST", ApiPaths.TOOLS_VALIDATE}, {"POST", ApiPaths.TOOLS_GENERATE},
      // ADR-0033 T10: optional owner, so KEYNEST_PUBLIC_TOOLS=signed-in works in a browser session.
      {"POST", ApiPaths.TOOLS_HASH_PASSWORD}, {"POST", ApiPaths.TOOLS_VERIFY_PASSWORD},
      {"POST", ApiPaths.VAULT_EXPORT_PREVIEW}, {"POST", ApiPaths.VAULT_EXPORT_DOWNLOAD},
      {"POST", ApiPaths.VAULT_RESTORE_PREVIEW}, {"POST", ApiPaths.VAULT_RESTORE_APPLY},
      {"POST", ApiPaths.VAULT_BATCH_DELETE}, {"POST", ApiPaths.VAULT_HEALTH}, {"GET", ApiPaths.ACCOUNT_PASSWORD_POLICY},
      {"PUT", ApiPaths.ACCOUNT_PASSWORD_POLICY}, {"POST", ApiPaths.AI_EXPLAIN}, {"POST", ApiPaths.AI_RULES_SUGGEST},
      {"POST", ApiPaths.ACCOUNT_PASSWORD_POLICY_PREVIEW}, {"POST", ApiPaths.OWNER_VERIFICATION_REQUEST},
      {"POST", ApiPaths.OWNER_VERIFICATION_CONFIRM}, {"POST", ApiPaths.AI_BREACH_CLEAN},
      {"POST", ApiPaths.AI_BREACH_READ}, {"POST", ApiPaths.AI_RULES_READ_ERROR}, {"POST", ApiPaths.VAULT_BREACH_CHECK},
      {"POST", ApiPaths.VAULT_ITEM_RULES_CORRECT}})
      assertThat(
        catalog.cookieAuthority(allowed[0], org.springframework.http.server.PathContainer.parsePath(allowed[1])))
        .as(allowed[0] + " " + allowed[1]).isTrue();
    for (String[] refused : new String[][]{{"PATCH", item}, {"PUT", ApiPaths.VAULT_ITEMS},
      {"DELETE", ApiPaths.VAULT_ITEMS}, {"GET", item + "/reveal"}, {"GET", ApiPaths.VAULT_EXPORT_PREVIEW},
      {"GET", ApiPaths.VAULT_RESTORE_APPLY}, {"PATCH", ApiPaths.VAULT_BATCH_DELETE}, {"GET", ApiPaths.VAULT_HEALTH},
      {"POST", "/api/v1/tools/seal"}, {"POST", "/api/v1/tools/open"}, {"POST", ApiPaths.ACCOUNT_PASSWORD_POLICY},
      {"POST", ApiPaths.AUTH_LOGOUT_ALL}, {"POST", ApiPaths.AUTH_PASSWORD_CHANGE}, {"POST", ApiPaths.AUTH_ME},
      {"GET", ApiPaths.AI_EXPLAIN}, {"GET", ApiPaths.AI_RULES_SUGGEST}, {"GET", ApiPaths.AI_BREACH_READ},
      {"GET", ApiPaths.AI_RULES_READ_ERROR}, {"GET", ApiPaths.VAULT_BREACH_CHECK},
      {"GET", ApiPaths.ACCOUNT_PASSWORD_POLICY_PREVIEW}, {"GET", ApiPaths.OWNER_VERIFICATION_REQUEST},
      {"POST", ApiPaths.REGISTRATION_ACTIVATE}, {"GET", "/api/v1/unclassified"}})
      assertThat(
        catalog.cookieAuthority(refused[0], org.springframework.http.server.PathContainer.parsePath(refused[1])))
        .as(refused[0] + " " + refused[1]).isFalse();
  }

  @Test
  void aCookieWithoutTheEnabledAuthorityIsNoCredential() throws Exception {
    var request = new MockHttpServletRequest("GET", ApiPaths.VAULT_ITEMS);
    request.addHeader("Cookie", "__Host-keynest-session=" + "A".repeat(43));
    var response = new MockHttpServletResponse();
    filter.doFilter(request, response, (req, res) -> {
      throw new AssertionError("Cookie reached the chain without an enabled authority");
    });
    assertThat(response.getStatus()).isEqualTo(401);
    verifyNoInteractions(auth);
  }

  @Test
  void bearerOwnerIsPublishedForTheChainAndClearedAfterwards() throws Exception {
    var owner = mock(dev.keynest.manager.auth.UserAccount.class);
    when(auth.requireUser("Bearer synthetic")).thenReturn(owner);
    var request = new MockHttpServletRequest("GET", ApiPaths.VAULT_ITEMS);
    request.addHeader("Authorization", "Bearer synthetic");
    var seen = new java.util.concurrent.atomic.AtomicReference<Object>();
    filter.doFilter(request, new MockHttpServletResponse(), (req, res) -> seen
      .set(dev.keynest.manager.auth.RequestOwner.require((jakarta.servlet.http.HttpServletRequest) req)));
    assertThat(seen.get()).isSameAs(owner);
    assertThat(request.getAttribute(dev.keynest.manager.auth.RequestOwner.ATTRIBUTE)).isNull();
  }

  @Test
  void missingAndDuplicateCredentialsCannotReachUnknownOrProtectedRoutes() throws Exception {
    for (String path : new String[]{ApiPaths.VAULT_ITEMS, "/api/v1/unclassified"}) {
      var request = new MockHttpServletRequest("GET", path);
      var response = new MockHttpServletResponse();
      filter.doFilter(request, response, (req, res) -> {
        throw new AssertionError("Protected chain reached");
      });
      assertThat(response.getStatus()).isEqualTo(401);
      assertThat(response.getContentAsString()).isEqualTo("{\"error\":\"authentication_required\"}");
      assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
    }
    var duplicate = new MockHttpServletRequest("GET", ApiPaths.VAULT_ITEMS);
    duplicate.addHeader("Authorization", "Bearer first");
    duplicate.addHeader("Authorization", "Bearer second");
    var response = new MockHttpServletResponse();
    filter.doFilter(duplicate, response, (req, res) -> {
      throw new AssertionError("Duplicate credential chain reached");
    });
    assertThat(response.getStatus()).isEqualTo(401);
    verifyNoInteractions(auth);
  }

  @Test
  void privateDispatchMarkerIsClearedAndAsyncDispatchRechecksRevocation() throws Exception {
    var request = new MockHttpServletRequest("GET", ApiPaths.VAULT_ITEMS);
    request.addHeader("Authorization", "Bearer synthetic");
    filter.doFilter(request, new MockHttpServletResponse(),
      (req, res) -> assertThat(req.getAttribute(CentralAuthenticationFilter.CHECKED)).isEqualTo(Boolean.TRUE));
    assertThat(request.getAttribute(CentralAuthenticationFilter.CHECKED)).isNull();
    when(auth.requireUser("Bearer synthetic")).thenThrow(new ResponseStatusException(HttpStatus.UNAUTHORIZED));
    request.setDispatcherType(DispatcherType.ASYNC);
    var response = new MockHttpServletResponse();
    filter.doFilter(request, response, (req, res) -> {
      throw new AssertionError("Revoked async chain reached");
    });
    assertThat(response.getStatus()).isEqualTo(401);
    verify(auth, times(2)).requireUser("Bearer synthetic");
  }

  @Test
  void optionalCredentialsAreVerifiedWhileIrrelevantPublicCredentialsStayIrrelevant() throws Exception {
    when(auth.requireUser(anyString())).thenThrow(new ResponseStatusException(HttpStatus.UNAUTHORIZED));
    var invalid = new MockHttpServletRequest("GET", ApiPaths.TOOLS_POLICY);
    invalid.addHeader("Authorization", "Bearer invalid");
    var response = new MockHttpServletResponse();
    filter.doFilter(invalid, response, (req, res) -> {
      throw new AssertionError("Invalid optional credential chain reached");
    });
    assertThat(response.getStatus()).isEqualTo(401);
    var calls = new AtomicInteger();
    var publicRequest = new MockHttpServletRequest("GET", ApiPaths.TOOLS_HEALTH);
    publicRequest.addHeader("Authorization", "Bearer invalid");
    filter.doFilter(publicRequest, new MockHttpServletResponse(), (req, res) -> calls.incrementAndGet());
    filter.doFilter(new MockHttpServletRequest("GET", ApiPaths.TOOLS_POLICY), new MockHttpServletResponse(),
      (req, res) -> calls.incrementAndGet());
    assertThat(calls.get()).isEqualTo(2);
    verify(auth).requireUser("Bearer invalid");
  }

  @Test
  void bulkAuthenticationRefusalsRetainTheirFixedTransportCodes() throws Exception {
    for (String[] target : new String[][]{{ApiPaths.VAULT_EXPORT_PREVIEW, "EXPORT_SESSION_REQUIRED"},
      {ApiPaths.VAULT_RESTORE_APPLY, "RESTORE_SESSION_REQUIRED"},
      {ApiPaths.VAULT_BATCH_DELETE, "DELETE_SESSION_REQUIRED"}}) {
      var response = new MockHttpServletResponse();
      filter.doFilter(new MockHttpServletRequest("POST", target[0]), response, (req, res) -> {
        throw new AssertionError("Bulk chain reached");
      });
      assertThat(response.getStatus()).isEqualTo(401);
      assertThat(response.getContentAsString()).isEqualTo("{\"code\":\"" + target[1] + "\"}");
    }
  }

  @Test
  void preflightDelegatesToSpringWithoutGrantingCorsItself() throws Exception {
    var request = new MockHttpServletRequest("OPTIONS", ApiPaths.VAULT_ITEMS);
    request.addHeader("Origin", "https://unlisted.example.invalid");
    request.addHeader("Access-Control-Request-Method", "POST");
    var response = new MockHttpServletResponse();
    var calls = new AtomicInteger();
    filter.doFilter(request, response, (req, res) -> calls.incrementAndGet());
    assertThat(calls.get()).isEqualTo(1);
    assertThat(response.getHeader("Access-Control-Allow-Origin")).isNull();
    verifyNoInteractions(auth);
  }

  @Test
  void downstreamFailureCannotRetainTheAuthenticationMarker() {
    var request = new MockHttpServletRequest("GET", ApiPaths.VAULT_ITEMS);
    request.addHeader("Authorization", "Bearer synthetic");
    assertThatThrownBy(() -> filter.doFilter(request, new MockHttpServletResponse(), (req, res) -> {
      throw new IllegalStateException("synthetic failure");
    })).isInstanceOf(IllegalStateException.class);
    assertThat(request.getAttribute(CentralAuthenticationFilter.CHECKED)).isNull();
  }
}
