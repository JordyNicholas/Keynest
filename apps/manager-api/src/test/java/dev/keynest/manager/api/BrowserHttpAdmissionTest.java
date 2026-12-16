package dev.keynest.manager.api;

import static org.assertj.core.api.Assertions.assertThat;
import java.util.Arrays;
import java.util.Base64;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.server.ResponseStatusException;

class BrowserHttpAdmissionTest {
  private final BrowserHttpAdmission admission = new BrowserHttpAdmission("https://vault.example.invalid");

  @Test
  void trustedCanonicalOriginIsConfigurationNotIncomingHostOrForwarding() {
    for (String origin : Arrays.asList(null, "", "http://vault.example.invalid", "https://VAULT.example.invalid",
      "https://vault.example.invalid/", "https://vault.example.invalid:443", "https://vault.example.invalid:0",
      "https://vault.example.invalid:65536", "https://user@vault.example.invalid", "https://vault.example.invalid?x",
      "https://vault.example.invalid#x", "https://vault.example.invalid.", "https://vault.example.invalid/path")) {
      boolean fixed = false;
      try {
        new BrowserHttpAdmission(origin);
      } catch (IllegalArgumentException failure) {
        fixed = "Canonical HTTPS browser origin required".equals(failure.getMessage()) && failure.getCause() == null;
      }
      assertThat(fixed).isTrue();
    }
    var request = request(BrowserHttpAdmission.Operation.BOOTSTRAP);
    request.addHeader("Host", "other.example.invalid");
    request.addHeader("Forwarded", "host=other.example.invalid;proto=http");
    request.addHeader("X-Forwarded-Host", "other.example.invalid");
    assertThat(admission.admit(request).credential().isEmpty()).isTrue();
    assertThat(new BrowserHttpAdmission("https://vault.example.invalid:8443") != null).isTrue();
    assertThat(new BrowserHttpAdmission("https://[::1]:8443") != null).isTrue();
  }

  @Test
  void everyControlRouteHasAnExplicitMethodAndCredentialShape() {
    for (var operation : BrowserHttpAdmission.Operation.values()) {
      var request = request(operation);
      if (operation != BrowserHttpAdmission.Operation.BOOTSTRAP && operation != BrowserHttpAdmission.Operation.CLEAR)
        cookie(request,
          operation == BrowserHttpAdmission.Operation.LOGIN
            || operation == BrowserHttpAdmission.Operation.LOGIN_SECOND_FACTOR
              ? BrowserCredentialParser.BOOTSTRAP_COOKIE
              : BrowserCredentialParser.SESSION_COOKIE);
      var result = admission.admit(request);
      assertThat(result.operation() == operation).isTrue();
      assertThat("BrowserAdmission[redacted]".equals(result.toString())).isTrue();
      request.setMethod("OPTIONS");
      assertThat(status(request, 405)).isTrue();
    }
  }

  @Test
  void clearNeedsTheBrowserMarkerAndAcceptsAnyOrNoCredential() {
    var anonymous = request(BrowserHttpAdmission.Operation.CLEAR);
    assertThat(admission.admit(anonymous).credential().isEmpty()).isTrue();
    for (String name : new String[]{BrowserCredentialParser.BOOTSTRAP_COOKIE, BrowserCredentialParser.SESSION_COOKIE}) {
      var withCookie = request(BrowserHttpAdmission.Operation.CLEAR);
      cookie(withCookie, name);
      assertThat(admission.admit(withCookie).credential().isPresent()).isTrue();
    }
    var unmarked = request(BrowserHttpAdmission.Operation.CLEAR);
    unmarked.removeHeader("X-Keynest-Browser");
    assertThat(status(unmarked, 403)).isTrue();
  }

  @Test
  void originMustBeOneExactHeaderEvenWhenHostAndForwardedHeadersMatch() {
    for (String origin : new String[]{"null", "https://sibling.example.invalid",
      "https://vault.example.invalid.evil.invalid", "https://vault.example.invalid/",
      "https://vault.example.invalid:443", "https://vault.example.invalid https://other.invalid"}) {
      var request = request(BrowserHttpAdmission.Operation.BOOTSTRAP);
      request.removeHeader("Origin");
      request.addHeader("Origin", origin);
      assertThat(status(request, 403)).isTrue();
    }
    var missing = request(BrowserHttpAdmission.Operation.BOOTSTRAP);
    missing.removeHeader("Origin");
    assertThat(status(missing, 403)).isTrue();
    var repeated = request(BrowserHttpAdmission.Operation.BOOTSTRAP);
    repeated.addHeader("Origin", "https://vault.example.invalid");
    assertThat(status(repeated, 400)).isTrue();
  }

  @Test
  void fetchMetadataCannotAdmitSiblingSitesNavigationOrForms() {
    for (var pair : new String[][]{{"Sec-Fetch-Site", "same-site"}, {"Sec-Fetch-Site", "cross-site"},
      {"Sec-Fetch-Site", "none"}, {"Sec-Fetch-Mode", "navigate"}, {"Sec-Fetch-Mode", "no-cors"},
      {"Sec-Fetch-Dest", "document"}, {"Sec-Fetch-User", "?1"}}) {
      var request = request(BrowserHttpAdmission.Operation.BOOTSTRAP);
      request.addHeader(pair[0], pair[1]);
      assertThat(status(request, 403)).isTrue();
    }
    var same = request(BrowserHttpAdmission.Operation.BOOTSTRAP);
    same.addHeader("Sec-Fetch-Site", "same-origin");
    same.addHeader("Sec-Fetch-Mode", "cors");
    same.addHeader("Sec-Fetch-Dest", "empty");
    assertThat(admission.admit(same).credential().isEmpty()).isTrue();
    same.addHeader("Sec-Fetch-Site", "same-origin");
    assertThat(status(same, 400)).isTrue();
  }

  @Test
  void encodedAliasesWrongMethodsQueriesAndRedispatchesHaveNoGrant() {
    for (String path : new String[]{"/api/v1/browser/login/", "/api/v1/browser//login", "/api/v1/browser/%6cogin",
      "/api/v1/browser/login;extra=x", "/api/v1/browser/unknown", "/api/v1/browser/session/../bootstrap"}) {
      var request = request(BrowserHttpAdmission.Operation.BOOTSTRAP);
      request.setRequestURI(path);
      assertThat(status(request, 404)).isTrue();
    }
    for (var dispatch : jakarta.servlet.DispatcherType.values()) {
      if (dispatch == jakarta.servlet.DispatcherType.REQUEST)
        continue;
      var request = request(BrowserHttpAdmission.Operation.BOOTSTRAP);
      request.setDispatcherType(dispatch);
      assertThat(status(request, 400)).isTrue();
    }
    var query = request(BrowserHttpAdmission.Operation.BOOTSTRAP);
    query.setQueryString("");
    assertThat(status(query, 400)).isTrue();
    var mounted = request(BrowserHttpAdmission.Operation.BOOTSTRAP);
    mounted.setContextPath("/keynest");
    mounted.setRequestURI("/keynest/api/v1/browser/bootstrap");
    assertThat(admission.admit(mounted).credential().isEmpty()).isTrue();
  }

  @Test
  void duplicateMalformedAndMixedCredentialsNeverSelectAFallback() {
    for (int variant = 0; variant < 5; variant++) {
      var request = request(BrowserHttpAdmission.Operation.LOGIN);
      cookie(request, BrowserCredentialParser.BOOTSTRAP_COOKIE);
      if (variant == 0)
        cookie(request, BrowserCredentialParser.BOOTSTRAP_COOKIE);
      if (variant == 1)
        cookie(request, BrowserCredentialParser.SESSION_COOKIE);
      if (variant == 2)
        request.addHeader("Authorization", "Bearer " + raw());
      if (variant == 3)
        request.addHeader("Cookie", BrowserCredentialParser.SESSION_COOKIE + "=malformed");
      if (variant == 4)
        request.addHeader("Cookie", "unrelated=" + "x".repeat(8192));
      assertThat(status(request, 400)).isTrue();
    }
    var bearer = request(BrowserHttpAdmission.Operation.BOOTSTRAP);
    bearer.addHeader("Authorization", "Bearer " + raw());
    assertThat(status(bearer, 400)).isTrue();
    var absent = request(BrowserHttpAdmission.Operation.LOGIN);
    assertThat(status(absent, 401)).isTrue();
    var bootstrapOnly = request(BrowserHttpAdmission.Operation.SESSION);
    cookie(bootstrapOnly, BrowserCredentialParser.BOOTSTRAP_COOKIE);
    assertThat(status(bootstrapOnly, 401)).isTrue();
  }

  @Test
  void csrfAndBrowserMarkerHeaderBoundsAreCheckedWithoutComparingOrAllocatingState() {
    for (String name : new String[]{"X-Keynest-Browser", BrowserCsrfComponents.HEADER, "Content-Type"}) {
      var request = request(BrowserHttpAdmission.Operation.BOOTSTRAP);
      var repeated = new jakarta.servlet.http.HttpServletRequestWrapper(request) {
        @Override
        public java.util.Enumeration<String> getHeaders(String header) {
          if (header.equalsIgnoreCase(name)) {
            String value = name.equals(BrowserCsrfComponents.HEADER)
              ? "x"
              : name.equals("Content-Type") ? "application/json" : "1";
            return java.util.Collections.enumeration(java.util.List.of(value, value));
          }
          return super.getHeaders(header);
        }
      };
      assertThat(status(repeated, 400)).isTrue();
    }
    var oversized = request(BrowserHttpAdmission.Operation.BOOTSTRAP);
    oversized.addHeader(BrowserCsrfComponents.HEADER, "x".repeat(513));
    assertThat(status(oversized, 400)).isTrue();
    var marker = request(BrowserHttpAdmission.Operation.BOOTSTRAP);
    marker.removeHeader("X-Keynest-Browser");
    assertThat(status(marker, 403)).isTrue();
  }

  @Test
  void contentTypesEncodingsAndGetBodiesCannotChangeTheControlContract() {
    for (String type : new String[]{"text/plain", "application/x-www-form-urlencoded",
      "application/json;charset=ISO-8859-1", "application/json;extra=x", "malformed"}) {
      var request = request(BrowserHttpAdmission.Operation.BOOTSTRAP);
      request.setContentType(type);
      assertThat(status(request, 415)).isTrue();
    }
    var encoded = request(BrowserHttpAdmission.Operation.BOOTSTRAP);
    encoded.addHeader("Content-Encoding", "gzip");
    assertThat(status(encoded, 415)).isTrue();
    var get = request(BrowserHttpAdmission.Operation.SESSION);
    cookie(get, BrowserCredentialParser.SESSION_COOKIE);
    get.setContent(new byte[]{1});
    assertThat(status(get, 400)).isTrue();
    var chunked = request(BrowserHttpAdmission.Operation.SESSION);
    cookie(chunked, BrowserCredentialParser.SESSION_COOKIE);
    chunked.addHeader("Transfer-Encoding", "chunked");
    assertThat(status(chunked, 400)).isTrue();
  }

  @Test
  void ambiguousOrUnsupportedFramingRefusesBeforeAnyBodyRead() {
    for (String length : new String[]{"-1", "+1", "01", "99999999999999999999", "1, 1"}) {
      var request = request(BrowserHttpAdmission.Operation.BOOTSTRAP);
      request.addHeader("Content-Length", length);
      assertThat(status(request, 400)).isTrue();
    }
    var mixed = request(BrowserHttpAdmission.Operation.BOOTSTRAP);
    mixed.addHeader("Content-Length", "2");
    mixed.addHeader("Transfer-Encoding", "chunked");
    assertThat(status(mixed, 400)).isTrue();
    var duplicate = request(BrowserHttpAdmission.Operation.BOOTSTRAP);
    duplicate.addHeader("Content-Length", "2");
    duplicate.addHeader("Content-Length", "2");
    assertThat(status(duplicate, 400)).isTrue();
    var chunked = request(BrowserHttpAdmission.Operation.BOOTSTRAP);
    chunked.addHeader("Transfer-Encoding", "chunked");
    assertThat(admission.admit(chunked).operation() == BrowserHttpAdmission.Operation.BOOTSTRAP).isTrue();
  }

  @Test
  void discoveryAcceptsBrowserGetWithoutOriginButNeverAHostilePresentedOriginOrMetadata() {
    var request = request(BrowserHttpAdmission.Operation.SESSION);
    cookie(request, BrowserCredentialParser.SESSION_COOKIE);
    request.removeHeader("Origin");
    request.addHeader(BrowserCsrfComponents.HEADER, "comparison-is-still-required");
    request.addHeader("Sec-Fetch-Site", "same-origin");
    assertThat(admission.admit(request).operation() == BrowserHttpAdmission.Operation.SESSION).isTrue();
    request.addHeader("Origin", "https://other.example.invalid");
    assertThat(status(request, 403)).isTrue();
    request.removeHeader("Origin");
    request.removeHeader("Sec-Fetch-Site");
    request.addHeader("Sec-Fetch-Site", "same-site");
    assertThat(status(request, 403)).isTrue();
  }

  private boolean status(jakarta.servlet.http.HttpServletRequest request, int expected) {
    try {
      admission.admit(request);
      return false;
    } catch (ResponseStatusException failure) {
      return failure.getStatusCode().value() == expected && failure.getCause() == null
        && "browser request refused".equals(failure.getReason());
    }
  }
  private MockHttpServletRequest request(BrowserHttpAdmission.Operation operation) {
    var request = new MockHttpServletRequest(operation.method, operation.path);
    request.addHeader("Origin", "https://vault.example.invalid");
    if (operation != BrowserHttpAdmission.Operation.SESSION)
      request.setContentType("application/json");
    if (operation == BrowserHttpAdmission.Operation.BOOTSTRAP || operation == BrowserHttpAdmission.Operation.CLEAR)
      request.addHeader("X-Keynest-Browser", "1");
    return request;
  }
  private void cookie(MockHttpServletRequest request, String name) {
    request.addHeader("Cookie", name + "=" + raw());
  }
  private static String raw() {
    byte[] bytes = new byte[32];
    new java.security.SecureRandom().nextBytes(bytes);
    try {
      return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    } finally {
      Arrays.fill(bytes, (byte) 0);
    }
  }
}
