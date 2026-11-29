package dev.keynest.manager.api;

import static org.assertj.core.api.Assertions.assertThat;

import dev.keynest.manager.auth.SessionTokenDigest;
import dev.keynest.manager.auth.csrf.BrowserCsrfState;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpSession;
import java.io.ByteArrayOutputStream;
import java.io.NotSerializableException;
import java.io.ObjectOutputStream;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.csrf.CsrfFilter;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Real maintained components over both database dialects, with no registered authentication/filter path. */
@ExtendWith(OutputCaptureExtension.class)
abstract class BrowserCsrfComponentsContract {
  @Autowired
  DataSource source;
  @Autowired
  PlatformTransactionManager manager;
  @Autowired
  JdbcTemplate jdbc;
  @Autowired
  ApplicationContext application;
  MutableClock clock;
  BrowserCsrfState state;
  BrowserCsrfComponents components;

  @BeforeEach
  void isolatedState() {
    for (String table : new String[]{"browser_csrf_sessions", "browser_csrf_bootstraps", "browser_csrf_admissions",
      "browser_csrf_clients", "verification_delivery_jobs", "verification_challenges", "expiry_notification_outbox",
      "vault_items", "auth_sessions", "users"})
      jdbc.update("DELETE FROM " + table);
    clock = new MutableClock();
    state = new BrowserCsrfState(source, manager, clock);
    components = new BrowserCsrfComponents(state);
  }

  @Test
  void dependencyDoesNotRegisterSecurityChainCsrfFilterOrDefaultLogin() {
    assertThat(application.getBeansOfType(SecurityFilterChain.class).isEmpty()).isTrue();
    assertThat(application.getBeansOfType(CsrfFilter.class).isEmpty()).isTrue();
    assertThat(
      application.getBeansOfType(org.springframework.security.core.userdetails.UserDetailsService.class).isEmpty())
      .isTrue();
  }

  @Test
  void absentDeferredAndUnknownBindingsNeverAllocateOrCreateServletState() throws Exception {
    var repository = new BrowserCsrfComponents.Repository(state);
    for (String method : new String[]{"GET", "HEAD", "POST"}) {
      var request = request(method);
      var binding = candidate(BrowserCredentialParser.Channel.BOOTSTRAP);
      try (var scope = new BrowserCsrfComponents.Scope(request, binding)) {
        var deferred = repository.loadDeferredToken(scope, new MockHttpServletResponse());
        assertThat(total()).isZero();
        assertThat(fixedFailure(deferred::get)).isTrue();
        assertThat(fixedFailure(deferred::isGenerated)).isTrue();
      }
      assertThat(components.presentation(request, new MockHttpServletResponse(), binding).isEmpty()).isTrue();
      assertThat(components.presentation(request, new MockHttpServletResponse(), null).isEmpty()).isTrue();
      var response = new MockHttpServletResponse();
      assertThat(components.verify(request, response, binding)).isFalse();
      refused(response, 403);
      assertThat(total()).isZero();
    }
  }

  @Test
  void deferredAbsenceStaysAbsentWithinTheScopeAfterAnotherRequestAllocatesTheBinding() {
    var binding = candidate(BrowserCredentialParser.Channel.BOOTSTRAP);
    var repository = new BrowserCsrfComponents.Repository(state);
    try (var scope = new BrowserCsrfComponents.Scope(request("GET"), binding)) {
      var deferred = repository.loadDeferredToken(scope, new MockHttpServletResponse());
      assertThat(fixedFailure(deferred::get)).isTrue();
      assertThat(components.admitBootstrap(request("POST"), binding.digest(), "test-client"))
        .isEqualTo(BrowserCsrfState.Admission.ACCEPTED);
      assertThat(fixedFailure(deferred::get)).isTrue();
      assertThat(fixedFailure(deferred::isGenerated)).isTrue();
    }
    assertThat(!masked(binding).isEmpty()).isTrue();
  }

  @Test
  void spiGenerationAndSaveCannotBypassAdmissionOrDeleteExistingState() {
    var binding = bootstrap();
    var repository = new BrowserCsrfComponents.Repository(state);
    var request = request("POST");
    var response = new MockHttpServletResponse();
    try (var scope = new BrowserCsrfComponents.Scope(request, binding)) {
      CsrfToken token = repository.loadToken(scope);
      assertThat(fixedFailure(() -> repository.generateToken(scope))).isTrue();
      assertThat(fixedFailure(() -> repository.saveToken(token, scope, response))).isTrue();
      assertThat(fixedFailure(() -> repository.saveToken(null, scope, response))).isTrue();
      assertThat(repository.loadDeferredToken(scope, response).isGenerated()).isFalse();
    }
    assertThat(fixedFailure(() -> repository.loadToken(request))).isTrue();
    assertThat(total()).isEqualTo(3);
    assertThat(!masked(binding).isEmpty()).isTrue();
  }

  @Test
  void explicitGenerationUsesFrameworkMaskingWithoutRotatingOrRefreshingStoredValue() throws Exception {
    var binding = bootstrap();
    String expected = expected(binding);
    Object gate = jdbc.queryForObject("SELECT turn FROM browser_csrf_gate WHERE id = 1", Boolean.class);
    String first = masked(binding), second = masked(binding);
    assertThat(!first.equals(second) && !first.equals(expected) && !second.equals(expected)).isTrue();
    assertThat(first.length() <= 512).isTrue();
    assertThat(expected(binding).equals(expected)).isTrue();
    assertThat(jdbc.queryForObject("SELECT turn FROM browser_csrf_gate WHERE id = 1", Boolean.class).equals(gate))
      .isTrue();
    assertThat(components.admitBootstrap(request("POST"), binding.digest(), "test-client"))
      .isEqualTo(BrowserCsrfState.Admission.EXISTS);
    assertThat(expected(binding).equals(expected)).isTrue();
    assertThat(rows("browser_csrf_admissions")).isEqualTo(1);
    for (String method : new String[]{"GET", "HEAD", "POST", "OPTIONS", "TRACE"}) {
      var request = request(method);
      request.addHeader(BrowserCsrfComponents.HEADER, first);
      var response = new MockHttpServletResponse();
      assertThat(components.verify(request, response, binding)).isTrue();
      noCookie(response);
      assertThat(request.getAttribute(CsrfToken.class.getName()) == null).isTrue();
    }
    assertThat(rows("auth_sessions")).isZero();
    assertThat(rows("users")).isZero();
  }

  @Test
  void headerMustBeSingleBoundedAsciiAndMaskedAndFailuresDoNotLeak(CapturedOutput output) throws Exception {
    var binding = bootstrap();
    String expected = expected(binding), masked = masked(binding);
    var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory
      .getLogger("org.springframework.security.web.csrf");
    var previous = logger.getLevel();
    logger.setLevel(ch.qos.logback.classic.Level.TRACE);
    try {
      for (String invalid : new String[]{"", expected, "not!base64", "a".repeat(513), "bad\nvalue", "non-ascii-\u00e9",
        masked + "," + masked}) {
        var request = request("POST");
        request.setRequestURI("/" + masked);
        request.setQueryString("untrusted=" + expected);
        request.addHeader(BrowserCsrfComponents.HEADER, invalid);
        var response = new MockHttpServletResponse();
        assertThat(components.verify(request, response, binding)).isFalse();
        refused(response, 403);
      }
      var duplicate = request("POST");
      duplicate.addHeader(BrowserCsrfComponents.HEADER, masked);
      duplicate.addHeader(BrowserCsrfComponents.HEADER, masked);
      assertThat(components.verify(duplicate, new MockHttpServletResponse(), binding)).isFalse();
      assertThat(!output.getAll().contains(expected) && !output.getAll().contains(masked)).isTrue();
    } finally {
      logger.setLevel(previous);
    }
    assertThat(total()).isEqualTo(3);
  }

  @Test
  void matchingQueryOrFormParameterNeverSubstitutesForTheHeader() throws Exception {
    var binding = bootstrap();
    String mask = masked(binding);
    var request = request("POST");
    request.addParameter("_csrf", mask);
    request.setQueryString("_csrf=" + mask);
    assertThat(components.verify(request, new MockHttpServletResponse(), binding)).isFalse();
    request.addHeader("X-CSRF-TOKEN", mask);
    assertThat(components.verify(request, new MockHttpServletResponse(), binding)).isFalse();
    request.addHeader(BrowserCsrfComponents.HEADER.toLowerCase(java.util.Locale.ROOT), mask);
    assertThat(components.verify(request, new MockHttpServletResponse(), binding)).isTrue();
  }

  @Test
  void csrfValuesCannotCrossBootstrapSessionOrBearerNamespaces() throws Exception {
    var first = bootstrap();
    var second = bootstrap();
    String mask = masked(first);
    var request = request("POST");
    request.addHeader(BrowserCsrfComponents.HEADER, mask);
    assertThat(components.verify(request, new MockHttpServletResponse(), second)).isFalse();
    for (var channel : new BrowserCredentialParser.Channel[]{BrowserCredentialParser.Channel.BROWSER_COOKIE,
      BrowserCredentialParser.Channel.BEARER}) {
      var wrong = new BrowserCredentialParser.Candidate(channel, first.digest());
      assertThat(components.verify(request, new MockHttpServletResponse(), wrong)).isFalse();
      assertThat(components.presentation(request, new MockHttpServletResponse(), wrong).isEmpty()).isTrue();
    }
    var cookie = cookie();
    assertThat(components.verify(request, new MockHttpServletResponse(), cookie)).isFalse();
    var correct = request("GET");
    correct.addHeader(BrowserCsrfComponents.HEADER, masked(cookie));
    assertThat(components.verify(correct, new MockHttpServletResponse(), cookie)).isTrue();
  }

  @Test
  void absoluteBootstrapExpiryIsNotExtendedByPresentationsOrCachedHandles() throws Exception {
    var binding = bootstrap();
    String mask = masked(binding);
    var repository = new BrowserCsrfComponents.Repository(state);
    try (var scope = new BrowserCsrfComponents.Scope(request("GET"), binding)) {
      CsrfToken token = repository.loadDeferredToken(scope, new MockHttpServletResponse()).get();
      clock.advance(299);
      assertThat(!masked(binding).isEmpty()).isTrue();
      clock.advance(1);
      assertThat(fixedFailure(token::getToken)).isTrue();
      assertThat(components.presentation(request("POST"), new MockHttpServletResponse(), binding).isEmpty()).isTrue();
      var request = request("POST");
      request.addHeader(BrowserCsrfComponents.HEADER, mask);
      assertThat(components.verify(request, new MockHttpServletResponse(), binding)).isFalse();
    }
    assertThat(total()).isEqualTo(3);
  }

  @Test
  void cookieBindingRequiresWritableOwnerTransactionAndFreshCorrectParent() throws Exception {
    UUID owner = owner();
    var binding = candidate(BrowserCredentialParser.Channel.BROWSER_COOKIE);
    insertSession(owner, binding, "BEARER");
    assertThat(fixedFailure(() -> new TransactionTemplate(manager)
      .executeWithoutResult(s -> components.bindSession(request("POST"), owner, binding.digest())))).isTrue();
    jdbc.update("UPDATE auth_sessions SET transport_kind = 'BROWSER_COOKIE'");
    assertThat(fixedFailure(() -> components.bindSession(request("POST"), owner, binding.digest()))).isTrue();
    assertThat(fixedFailure(() -> new TransactionTemplate(manager)
      .executeWithoutResult(s -> components.bindSession(request("POST"), UUID.randomUUID(), binding.digest()))))
      .isTrue();
    new TransactionTemplate(manager)
      .executeWithoutResult(s -> components.bindSession(request("POST"), owner, binding.digest()));
    String mask = masked(binding);
    var request = request("GET");
    request.addHeader(BrowserCsrfComponents.HEADER, mask);
    assertThat(components.verify(request, new MockHttpServletResponse(), binding)).isTrue();
    jdbc.update("UPDATE auth_sessions SET transport_kind = 'BEARER'");
    assertThat(components.verify(request, new MockHttpServletResponse(), binding)).isFalse();
    jdbc.update("UPDATE auth_sessions SET transport_kind = 'BROWSER_COOKIE', expires_at = ?",
      clock.instant().atOffset(ZoneOffset.UTC));
    assertThat(components.verify(request, new MockHttpServletResponse(), binding)).isFalse();
    jdbc.update("DELETE FROM users WHERE id = ?", owner);
    assertThat(rows("browser_csrf_sessions")).isZero();
    assertThat(components.verify(request, new MockHttpServletResponse(), binding)).isFalse();
  }

  @Test
  void dispatchAndFrameworkSkipAttributesCannotBypassAnExplicitCheck() throws Exception {
    var binding = bootstrap();
    for (DispatcherType dispatch : DispatcherType.values()) {
      var request = request("GET");
      request.setDispatcherType(dispatch);
      CsrfFilter.skipRequest(request);
      request.setAttribute(CsrfFilter.class.getName() + ".FILTERED", Boolean.TRUE);
      request.setAttribute("jakarta.servlet.error.request_uri", "/original");
      assertThat(components.verify(request, new MockHttpServletResponse(), binding)).isFalse();
      request.addHeader(BrowserCsrfComponents.HEADER, masked(binding));
      assertThat(components.verify(request, new MockHttpServletResponse(), binding)).isTrue();
      assertThat(request.getDispatcherType() == dispatch).isTrue();
      assertThat(Boolean.TRUE.equals(request.getAttribute(CsrfFilter.class.getName() + ".FILTERED"))).isTrue();
    }
  }

  @Test
  void databaseFailureRefusesWithoutLocalGenerationOrFallback() throws Exception {
    var binding = bootstrap();
    String mask = masked(binding);
    jdbc.execute("ALTER TABLE browser_csrf_bootstraps RENAME TO synthetic_unavailable_bootstraps");
    try {
      var request = request("POST");
      request.addHeader(BrowserCsrfComponents.HEADER, mask);
      var response = new MockHttpServletResponse();
      assertThat(components.verify(request, response, binding)).isFalse();
      refused(response, 503);
      assertThat(fixedFailure(() -> components.presentation(request, new MockHttpServletResponse(), binding))).isTrue();
    } finally {
      jdbc.execute("ALTER TABLE synthetic_unavailable_bootstraps RENAME TO browser_csrf_bootstraps");
    }
    assertThat(total()).isEqualTo(3);
  }

  @Test
  void scopedExpectedValueCannotBeSerializedOrReusedAfterClose() throws Exception {
    var binding = bootstrap();
    var repository = new BrowserCsrfComponents.Repository(state);
    CsrfToken token;
    var scope = new BrowserCsrfComponents.Scope(request("GET"), binding);
    try (scope) {
      var deferred = repository.loadDeferredToken(scope, new MockHttpServletResponse());
      token = deferred.get();
      assertThat(deferred.get() == token).isTrue();
      assertThat(token.toString().equals("ScopedCsrfToken[redacted]")).isTrue();
      assertThat(serializationRefused(token)).isTrue();
    }
    assertThat(fixedFailure(token::getToken)).isTrue();
    assertThat(fixedFailure(() -> repository.loadToken(scope))).isTrue();
  }

  private BrowserCredentialParser.Candidate bootstrap() {
    var binding = candidate(BrowserCredentialParser.Channel.BOOTSTRAP);
    assertThat(components.admitBootstrap(request("POST"), binding.digest(), "test-client"))
      .isEqualTo(BrowserCsrfState.Admission.ACCEPTED);
    return binding;
  }
  private BrowserCredentialParser.Candidate cookie() {
    UUID owner = owner();
    var binding = candidate(BrowserCredentialParser.Channel.BROWSER_COOKIE);
    new TransactionTemplate(manager).executeWithoutResult(s -> {
      insertSession(owner, binding, "BROWSER_COOKIE");
      components.bindSession(request("POST"), owner, binding.digest());
    });
    return binding;
  }
  private UUID owner() {
    UUID owner = UUID.randomUUID();
    jdbc.update("INSERT INTO users (id,email,password_hash,created_at,legacy_access_granted) VALUES (?,?,?,?,TRUE)",
      owner, owner + "@example.invalid", "synthetic-unused-hash", clock.instant().atOffset(ZoneOffset.UTC));
    return owner;
  }
  private void insertSession(UUID owner, BrowserCredentialParser.Candidate binding, String transport) {
    jdbc.update(
      "INSERT INTO auth_sessions (id,user_id,token_digest,created_at,expires_at,transport_kind) VALUES (?,?,?,?,?,?)",
      UUID.randomUUID(), owner, binding.digest(), clock.instant().atOffset(ZoneOffset.UTC),
      clock.instant().plusSeconds(600).atOffset(ZoneOffset.UTC), transport);
  }
  private String expected(BrowserCredentialParser.Candidate binding) {
    try (var value = state.loadBootstrap(binding.digest()).orElseThrow()) {
      return value.useValue(String::new);
    }
  }
  private String masked(BrowserCredentialParser.Candidate binding) {
    var response = new MockHttpServletResponse();
    String value = components.presentation(request("POST"), response, binding).orElseThrow();
    noCookie(response);
    assertThat("no-store".equals(response.getHeader("Cache-Control"))).isTrue();
    return value;
  }
  private int rows(String table) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
  }
  private int total() {
    return rows("browser_csrf_bootstraps") + rows("browser_csrf_sessions") + rows("browser_csrf_clients")
      + rows("browser_csrf_admissions");
  }
  private static void noCookie(MockHttpServletResponse response) {
    assertThat(response.getHeaders("Set-Cookie").isEmpty() && response.getCookies().length == 0).isTrue();
  }
  private static void refused(MockHttpServletResponse response, int status) throws Exception {
    assertThat(response.getStatus()).isEqualTo(status);
    noCookie(response);
    assertThat("no-store".equals(response.getHeader("Cache-Control"))).isTrue();
    assertThat(response.getContentAsString()
      .equals(status == 403 ? "{\"error\":\"browser_csrf_required\"}" : "{\"error\":\"browser_csrf_unavailable\"}"))
      .isTrue();
  }
  private static MockHttpServletRequest request(String method) {
    var request = new MockHttpServletRequest() {
      @Override
      public HttpSession getSession() {
        throw new AssertionError("Unexpected servlet session access");
      }
      @Override
      public HttpSession getSession(boolean create) {
        return getSession();
      }
      @Override
      public String getParameter(String name) {
        throw new AssertionError("Unexpected parameter access");
      }
    };
    request.setMethod(method);
    request.setRequestURI("/api/v1/vault");
    return request;
  }
  private static BrowserCredentialParser.Candidate candidate(BrowserCredentialParser.Channel channel) {
    return new BrowserCredentialParser.Candidate(channel, SessionTokenDigest.digest(UUID.randomUUID().toString()));
  }
  private static boolean fixedFailure(Runnable action) {
    try {
      action.run();
      return false;
    } catch (RuntimeException failure) {
      return failure.getCause() == null && java.util.Set
        .of("Browser CSRF state required", "Explicit browser CSRF admission required",
          "Explicit browser CSRF lifecycle required", "Open browser CSRF scope required",
          "Browser CSRF state unavailable", "Browser CSRF mutation requires a writable owner transaction")
        .contains(failure.getMessage());
    }
  }
  private static boolean serializationRefused(Object token) throws Exception {
    try (var bytes = new ByteArrayOutputStream(); var output = new ObjectOutputStream(bytes)) {
      try {
        output.writeObject(token);
        return false;
      } catch (NotSerializableException expected) {
        return true;
      }
    }
  }
  static final class MutableClock extends Clock {
    private Instant value = Instant.parse("2030-01-01T00:00:00Z");
    void advance(long seconds) {
      value = value.plusSeconds(seconds);
    }
    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }
    @Override
    public Clock withZone(ZoneId zone) {
      return Clock.fixed(value, zone);
    }
    @Override
    public Instant instant() {
      return value;
    }
  }
}
