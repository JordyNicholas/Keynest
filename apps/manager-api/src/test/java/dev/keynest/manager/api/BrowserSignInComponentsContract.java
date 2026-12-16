package dev.keynest.manager.api;

import dev.keynest.manager.http.ClientIpResolver;
import static org.mockito.ArgumentMatchers.any;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;

import dev.keynest.manager.auth.AuthService;
import dev.keynest.manager.auth.BrowserSessionGrant;
import dev.keynest.manager.auth.BrowserSignInService;
import dev.keynest.manager.auth.SessionTokenDigest;
import dev.keynest.manager.auth.SessionTransport;
import dev.keynest.manager.auth.csrf.BrowserCsrfState;
import dev.keynest.manager.security.PasswordHashingService;
import dev.keynest.manager.testing.TestAccounts;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
abstract class BrowserSignInComponentsContract {
  @Autowired
  BrowserCsrfState state;
  @Autowired
  BrowserSignInService signIns;
  @Autowired
  ClientIpResolver clients;
  @Autowired
  dev.keynest.manager.auth.SecondFactorSignIn codeSteps;
  @Autowired
  AuthService auth;
  @Autowired
  dev.keynest.manager.auth.PasswordChangeService replacements;
  @Autowired
  dev.keynest.manager.auth.AuthenticatedSessionResolver resolver;
  @Autowired
  TestAccounts accounts;
  @Autowired
  JdbcTemplate jdbc;
  @Autowired
  PlatformTransactionManager manager;
  @MockitoSpyBean
  PasswordHashingService passwords;
  BrowserCsrfComponents csrf;
  BrowserSignInComponents flow;
  AuthService.AuthResponse bearer;
  String email;
  String password;

  @BeforeEach
  void disposableState() {
    for (String table : new String[]{"browser_csrf_sessions", "browser_csrf_bootstraps", "browser_csrf_admissions",
      "browser_csrf_clients", "verification_delivery_jobs", "verification_challenges", "expiry_notification_outbox",
      "vault_items", "auth_sessions", "users"})
      jdbc.update("DELETE FROM " + table);
    email = "signin-" + UUID.randomUUID() + "@example.invalid";
    password = UUID.randomUUID() + "Aa1!";
    bearer = accounts.register(email, password);
    csrf = new BrowserCsrfComponents(state);
    flow = new BrowserSignInComponents(signIns, csrf, clients, codeSteps);
  }

  @Test
  void correctBootstrapProofAndPasswordComposeIntoOneCommittedCookieGrant() throws Exception {
    var boot = bootstrap();
    var reads = new AtomicInteger();
    var request = request(boot, boot.mask);
    var response = new MockHttpServletResponse();
    char[] oldExpected;
    try (var stored = state.loadBootstrap(boot.candidate.digest()).orElseThrow()) {
      oldExpected = stored.useValue(char[]::clone);
    }
    try (var grant = flow.signInForBootstrap(request, response, candidate(request), () -> {
      reads.incrementAndGet();
      return new BrowserSignInComponents.Credentials(" " + email.toUpperCase(java.util.Locale.ROOT) + " ", password);
    }).orElseThrow()) {
      var binding = grant.session();
      assertThat(binding.ownerId().equals(bearer.userId()) && binding.transport() == SessionTransport.BROWSER_COOKIE)
        .isTrue();
      assertThat(state.loadBootstrap(boot.candidate.digest()).isEmpty()).isTrue();
      try (var current = state.loadSession(binding.digest()).orElseThrow()) {
        boolean changed = current.useValue(value -> !Arrays.equals(value, oldExpected));
        assertThat(changed).isTrue();
      }
      var presented = csrf.presentation(new MockHttpServletRequest("POST", "/internal-fixture"),
        new MockHttpServletResponse(),
        new BrowserCredentialParser.Candidate(BrowserCredentialParser.Channel.BROWSER_COOKIE, binding.digest()));
      assertThat(presented.isPresent()).isTrue();
      boolean bound = grant.useCredential(value -> value.length == 43 && !new String(value).equals(boot.raw)
        && SessionTokenDigest.digest(new String(value)).equals(binding.digest()));
      assertThat(bound).isTrue();
      assertThat(auth.requireUser(bearer.token()).getId().equals(bearer.userId())).isTrue();
    } finally {
      Arrays.fill(oldExpected, '\0');
    }
    assertThat(reads.get()).isEqualTo(1);
    assertThat(count("auth_sessions")).isEqualTo(2);
    assertThat(count("browser_csrf_sessions")).isEqualTo(1);
    noEmission(request, response);
  }

  @Test
  void committedResponseFailureClosesAReplacementGrantWithoutUndoingThePasswordOrSession() throws Exception {
    var boot = bootstrap();
    var login = request(boot, boot.mask);
    dev.keynest.manager.auth.AuthenticatedSession acting;
    try (var initial = flow.signInForBootstrap(login, new MockHttpServletResponse(), candidate(login),
      () -> new BrowserSignInComponents.Credentials(email, password)).orElseThrow()) {
      acting = initial.session();
    }
    var binding = new BrowserCredentialParser.Candidate(BrowserCredentialParser.Channel.BROWSER_COOKIE,
      acting.digest());
    var request = new MockHttpServletRequest("POST", "/internal-fixture");
    String mask = csrf.presentation(request, new MockHttpServletResponse(), binding).orElseThrow();
    request.addHeader(BrowserCsrfComponents.HEADER, mask);
    assertThat(csrf.verify(request, new MockHttpServletResponse(), binding)).isTrue();
    String next = UUID.randomUUID() + "Aa1!";
    try (var grant = replacements.changeBrowser(acting, password.toCharArray(), next.toCharArray(),
      () -> csrf.sessionNonce(request))) {
      var committed = grant.session();
      var response = new MockHttpServletResponse();
      response.setCommitted(true);
      boolean fixed = false;
      try {
        BrowserCookieWriter.session(response, grant);
      } catch (RuntimeException failure) {
        fixed = "Browser cookie delivery unavailable".equals(failure.getMessage()) && failure.getCause() == null;
      }
      assertThat(fixed && count("auth_sessions") == 1 && count("browser_csrf_sessions") == 1).isTrue();
      try (var stored = state.loadSession(committed.digest()).orElseThrow()) {
        assertThat(stored != null).isTrue();
      }
      boolean closed = false;
      try {
        grant.useCredential(value -> true);
      } catch (RuntimeException failure) {
        closed = true;
      }
      assertThat(closed).isTrue();
    }
    assertThat(status(() -> auth.requireUser(bearer.token()), 401)).isTrue();
    assertThat(auth.login(email, next).userId().equals(bearer.userId())).isTrue();
  }

  @Test
  void missingMalformedAndRepeatedCsrfHeadersRefuseBeforeBodyAndPasswordWork() throws Exception {
    var boot = bootstrap();
    var reads = new AtomicInteger();
    for (int variant = 0; variant < 3; variant++) {
      var request = request(boot, variant == 0 ? null : variant == 1 ? "not-a-mask" : boot.mask);
      if (variant == 2)
        request.addHeader(BrowserCsrfComponents.HEADER, boot.mask);
      var response = new MockHttpServletResponse();
      assertThat(flow.signInForBootstrap(request, response, candidate(request), () -> {
        reads.incrementAndGet();
        return new BrowserSignInComponents.Credentials(email, password);
      }).isEmpty()).isTrue();
      assertThat(response.getStatus()).isEqualTo(403);
      noEmission(request, response);
    }
    assertThat(reads.get()).isZero();
    assertThat(count("auth_sessions")).isEqualTo(1);
    assertThat(count("browser_csrf_sessions")).isZero();
    assertThat(present(boot)).isTrue();
  }

  @Test
  void parametersAndOtherHeadersCannotReplaceTheMaintainedCsrfHeader() throws Exception {
    var boot = bootstrap();
    var request = request(boot, null);
    var reads = new AtomicInteger();
    request.addParameter("_csrf", boot.mask);
    request.addHeader("X-XSRF-TOKEN", boot.mask);
    var response = new MockHttpServletResponse();
    assertThat(flow.signInForBootstrap(request, response, candidate(request), () -> {
      reads.incrementAndGet();
      return new BrowserSignInComponents.Credentials(email, password);
    }).isEmpty()).isTrue();
    assertThat(response.getStatus()).isEqualTo(403);
    assertThat(reads.get()).isZero();
  }

  @Test
  void csrfPresentationCannotCrossBootstrapBindings() throws Exception {
    var first = bootstrap();
    var second = bootstrap();
    var request = request(first, second.mask);
    var response = new MockHttpServletResponse();
    var reads = new AtomicInteger();
    assertThat(flow.signInForBootstrap(request, response, candidate(request), () -> {
      reads.incrementAndGet();
      return new BrowserSignInComponents.Credentials(email, password);
    }).isEmpty()).isTrue();
    assertThat(response.getStatus()).isEqualTo(403);
    assertThat(reads.get()).isZero();
    assertThat(present(first) && present(second)).isTrue();
    assertThat(count("browser_csrf_sessions")).isZero();
  }

  @Test
  void expiredBootstrapRefusesWithoutReadingTheBody() throws Exception {
    var boot = bootstrap();
    var created = OffsetDateTime.now().minusMinutes(6);
    jdbc.update("UPDATE browser_csrf_bootstraps SET created_at = ?, expires_at = ? WHERE binding_digest = ?", created,
      created.plusMinutes(5), boot.candidate.digest());
    var request = request(boot, boot.mask);
    var response = new MockHttpServletResponse();
    var reads = new AtomicInteger();
    assertThat(flow.signInForBootstrap(request, response, candidate(request), () -> {
      reads.incrementAndGet();
      return new BrowserSignInComponents.Credentials(email, password);
    }).isEmpty()).isTrue();
    assertThat(reads.get()).isZero();
    assertThat(response.getStatus()).isEqualTo(403);
  }

  @Test
  void wrongPasswordHasGenericAuthenticationFailureAndPreservesBootstrap() throws Exception {
    var boot = bootstrap();
    var request = request(boot, boot.mask);
    assertThat(status(() -> flow.signInForBootstrap(request, new MockHttpServletResponse(), candidate(request),
      () -> new BrowserSignInComponents.Credentials(email, UUID.randomUUID().toString())), 401)).isTrue();
    assertThat(present(boot)).isTrue();
    assertThat(count("auth_sessions")).isEqualTo(1);
  }

  @Test
  void missingAccountCannotIssueEvenWithAValidBootstrapPresentation() throws Exception {
    var boot = bootstrap();
    var request = request(boot, boot.mask);
    assertThat(status(
      () -> flow.signInForBootstrap(request, new MockHttpServletResponse(), candidate(request),
        () -> new BrowserSignInComponents.Credentials("missing-" + UUID.randomUUID() + "@example.invalid", password)),
      401)).isTrue();
    assertThat(present(boot)).isTrue();
    assertThat(count("users")).isEqualTo(1);
  }

  @Test
  void bodyReaderDiagnosticsAreReplacedAfterCsrfWithoutCallingPasswordWork() throws Exception {
    var boot = bootstrap();
    var request = request(boot, boot.mask);
    var response = new MockHttpServletResponse();
    String marker = UUID.randomUUID().toString();
    assertThat(flow.signInForBootstrap(request, response, candidate(request), () -> {
      throw new IllegalStateException(marker);
    }).isEmpty()).isTrue();
    assertThat(response.getStatus()).isEqualTo(400);
    assertThat(response.getContentAsString().equals("{\"error\":\"invalid_credentials_request\"}")
      && !response.getContentAsString().contains(marker)).isTrue();
    assertThat(present(boot)).isTrue();
    noEmission(request, response);
  }

  @Test
  void contextMisuseRefusesBeforeLazyBodyWork() throws Exception {
    var boot = bootstrap();
    var reads = new AtomicInteger();
    for (var channel : BrowserCredentialParser.Channel.values()) {
      if (channel == BrowserCredentialParser.Channel.BOOTSTRAP)
        continue;
      boolean refused = false;
      try {
        flow.signInForBootstrap(request(boot, boot.mask), new MockHttpServletResponse(),
          new BrowserCredentialParser.Candidate(channel, boot.candidate.digest()), () -> {
            reads.incrementAndGet();
            return new BrowserSignInComponents.Credentials(email, password);
          });
      } catch (IllegalArgumentException expected) {
        refused = "Invalid browser sign-in context".equals(expected.getMessage());
      }
      assertThat(refused).isTrue();
    }
    var wrongMethod = request(boot, boot.mask);
    wrongMethod.setMethod("GET");
    boolean refused = false;
    try {
      flow.signInForBootstrap(wrongMethod, new MockHttpServletResponse(), boot.candidate, () -> {
        reads.incrementAndGet();
        return null;
      });
    } catch (IllegalArgumentException expected) {
      refused = true;
    }
    assertThat(refused && reads.get() == 0).isTrue();
  }

  @Test
  void browserSignInIsAnonymousPasswordWorkFromTheResolvedClient() throws Exception {
    var boot = bootstrap();
    var request = request(boot, boot.mask);
    request.setRemoteAddr("198.51.100.41");
    org.mockito.Mockito.clearInvocations(passwords);
    try (var grant = flow.signInForBootstrap(request, new MockHttpServletResponse(), candidate(request),
      () -> new BrowserSignInComponents.Credentials(email, password)).orElseThrow()) {
      grant.session();
    }
    var work = org.mockito.ArgumentCaptor.forClass(PasswordHashingService.Work.class);
    org.mockito.Mockito.verify(passwords).verify(work.capture(), anyString(), anyString());
    assertThat(work.getValue().kind()).isEqualTo(PasswordHashingService.Kind.ANONYMOUS);
    assertThat(work.getValue().clientBucket()).isEqualTo(clients.resolve(request)).isNotEqualTo("unknown-peer");
  }

  @Test
  void managedSessionGenerationRefusesOutsideWritableIssuanceAndNeverCreatesServletSession() {
    var request = new MockHttpServletRequest("POST", "/internal-fixture");
    assertThat(fixedGenerationFailure(() -> csrf.sessionNonce(request))).isTrue();
    var readOnly = new TransactionTemplate(manager);
    readOnly.setReadOnly(true);
    readOnly
      .executeWithoutResult(status -> assertThat(fixedGenerationFailure(() -> csrf.sessionNonce(request))).isTrue());
    new TransactionTemplate(manager).executeWithoutResult(status -> {
      char[] value = csrf.sessionNonce(request);
      try {
        assertThat(value.length > 0 && request.getSession(false) == null).isTrue();
      } finally {
        Arrays.fill(value, '\0');
      }
    });
    assertThat(count("browser_csrf_sessions")).isZero();
  }

  @Test
  void consumedBootstrapCannotReadAnotherBodyOrIssueAnotherSession() throws Exception {
    var boot = bootstrap();
    var first = request(boot, boot.mask);
    try (var grant = flow.signInForBootstrap(first, new MockHttpServletResponse(), candidate(first),
      () -> new BrowserSignInComponents.Credentials(email, password)).orElseThrow()) {
      grant.session();
    }
    var reads = new AtomicInteger();
    var second = request(boot, boot.mask);
    var response = new MockHttpServletResponse();
    assertThat(flow.signInForBootstrap(second, response, candidate(second), () -> {
      reads.incrementAndGet();
      return new BrowserSignInComponents.Credentials(email, password);
    }).isEmpty()).isTrue();
    assertThat(reads.get()).isZero();
    assertThat(count("auth_sessions")).isEqualTo(2);
  }

  @Test
  void passwordWorkRunsOutsideTheIssuingAccountTransaction() throws Exception {
    var outside = new AtomicBoolean();
    doAnswer(call -> {
      outside.set(!TransactionSynchronizationManager.isActualTransactionActive());
      return call.callRealMethod();
    }).when(passwords).verify(any(), anyString(), anyString());
    var boot = bootstrap();
    var request = request(boot, boot.mask);
    try (var grant = flow.signInForBootstrap(request, new MockHttpServletResponse(), candidate(request),
      () -> new BrowserSignInComponents.Credentials(email, password)).orElseThrow()) {
      grant.session();
    }
    assertThat(outside.get()).isTrue();
  }

  @Test
  void browserFailureAndBearerAttemptShareTheActualAccountThrottle() throws Exception {
    var boot = bootstrap();
    var request = request(boot, boot.mask);
    assertThat(status(() -> flow.signInForBootstrap(request, new MockHttpServletResponse(), candidate(request),
      () -> new BrowserSignInComponents.Credentials(" " + email.toUpperCase(java.util.Locale.ROOT) + " ",
        "wrong candidate")),
      401)).isTrue();
    assertThat(status(() -> auth.login(email, password), 429)).isTrue();
    assertThat(present(boot)).isTrue();
  }

  @Test
  void admittedStrictBodyAndCommittedGrantProduceOnlySecureSessionCookieHeaders() throws Exception {
    var boot = bootstrap();
    var request = httpLogin(boot, boot.mask);
    var emitted = new java.util.ArrayList<String>();
    var response = new MockHttpServletResponse() {
      @Override
      public void addHeader(String name, String value) {
        if ("Set-Cookie".equalsIgnoreCase(name))
          emitted.add(value);
        super.addHeader(name, value);
      }
    };
    var admitted = new BrowserHttpAdmission("https://vault.example.invalid").admit(request);
    var grant = flow.signInForBootstrap(request, response, admitted.credential().orElseThrow(), () -> {
      try (var input = BrowserHttpInput.read(request, BrowserHttpInput.Shape.LOGIN)) {
        return input.credentials();
      }
    }).orElseThrow();
    var metadata = grant.session();
    var delivered = BrowserCookieWriter.session(response, grant);
    boolean exact = false, expiredBootstrap = false;
    for (String header : emitted) {
      if (header.startsWith(BrowserCredentialParser.SESSION_COOKIE + "=")) {
        String prefix = BrowserCredentialParser.SESSION_COOKIE + "=";
        String value = header.substring(prefix.length(), header.indexOf(';'));
        exact = value.length() == 43 && SessionTokenDigest.digest(value).equals(metadata.digest())
          && header.equals(prefix + value + "; Path=/; Secure; HttpOnly; SameSite=Lax");
      } else
        expiredBootstrap = header
          .equals(BrowserCredentialParser.BOOTSTRAP_COOKIE + "=; Path=/; Secure; HttpOnly; SameSite=Lax; Max-Age=0");
    }
    assertThat(exact && expiredBootstrap && emitted.size() == 2 && delivered == metadata).isTrue();
    assertThat(response.getContentAsByteArray().length == 0 && request.getSession(false) == null
      && "no-store".equals(response.getHeader("Cache-Control"))).isTrue();
    assertThat(closed(grant)).isTrue();
    var repeat = new MockHttpServletResponse();
    assertThat(
      fixedDelivery(() -> BrowserCookieWriter.session(repeat, grant)) && repeat.getHeaders("Set-Cookie").isEmpty())
      .isTrue();
    assertThat(count("auth_sessions")).isEqualTo(2);
  }

  @Test
  void maintainedCsrfRefusalPrecedesStrictHttpBodyReader() throws Exception {
    var boot = bootstrap();
    var request = httpLogin(boot, null);
    request.setContent(new byte[]{'{'});
    var admitted = new BrowserHttpAdmission("https://vault.example.invalid").admit(request);
    var response = new MockHttpServletResponse();
    var reads = new AtomicInteger();
    assertThat(flow.signInForBootstrap(request, response, admitted.credential().orElseThrow(), () -> {
      reads.incrementAndGet();
      try (var input = BrowserHttpInput.read(request, BrowserHttpInput.Shape.LOGIN)) {
        return input.credentials();
      }
    }).isEmpty()).isTrue();
    assertThat(reads.get() == 0 && response.getStatus() == 403 && present(boot)).isTrue();
    assertThat(count("auth_sessions")).isEqualTo(1);
    noEmission(request, response);
  }

  @Test
  void failedCookieDeliveryClosesTheGrantWithoutPretendingCommittedAuthorityRolledBack() throws Exception {
    var boot = bootstrap();
    var request = httpLogin(boot, boot.mask);
    var admitted = new BrowserHttpAdmission("https://vault.example.invalid").admit(request);
    var grant = flow
      .signInForBootstrap(request, new MockHttpServletResponse(), admitted.credential().orElseThrow(), () -> {
        try (var input = BrowserHttpInput.read(request, BrowserHttpInput.Shape.LOGIN)) {
          return input.credentials();
        }
      }).orElseThrow();
    var broken = new MockHttpServletResponse() {
      @Override
      public void addHeader(String name, String value) {
        throw new IllegalStateException(UUID.randomUUID().toString());
      }
    };
    assertThat(fixedDelivery(() -> BrowserCookieWriter.session(broken, grant)) && closed(grant)).isTrue();
    assertThat(!present(boot) && broken.getHeaders("Set-Cookie").isEmpty()).isTrue();
    assertThat(count("auth_sessions")).isEqualTo(2);
    assertThat(count("browser_csrf_sessions")).isEqualTo(1);
  }

  @Test
  void anAlreadyCommittedResponseCannotLeaveTheIssuedGrantAvailableForReuse() throws Exception {
    var boot = bootstrap();
    var request = httpLogin(boot, boot.mask);
    var admitted = new BrowserHttpAdmission("https://vault.example.invalid").admit(request);
    var grant = flow
      .signInForBootstrap(request, new MockHttpServletResponse(), admitted.credential().orElseThrow(), () -> {
        try (var input = BrowserHttpInput.read(request, BrowserHttpInput.Shape.LOGIN)) {
          return input.credentials();
        }
      }).orElseThrow();
    var committed = new MockHttpServletResponse();
    committed.setCommitted(true);
    assertThat(fixedDelivery(() -> BrowserCookieWriter.session(committed, grant)) && closed(grant)).isTrue();
    assertThat(committed.getHeaders("Set-Cookie").isEmpty() && !present(boot)).isTrue();
    assertThat(count("auth_sessions")).isEqualTo(2);
  }

  @Test
  void browserStyleDiscoveryWithoutOriginStillRequiresBoundMaintainedCsrfAndFreshSessionResolution() throws Exception {
    var boot = bootstrap();
    var login = httpLogin(boot, boot.mask);
    var admitted = new BrowserHttpAdmission("https://vault.example.invalid").admit(login);
    dev.keynest.manager.auth.AuthenticatedSession binding;
    String raw;
    try (var grant = flow
      .signInForBootstrap(login, new MockHttpServletResponse(), admitted.credential().orElseThrow(), () -> {
        try (var input = BrowserHttpInput.read(login, BrowserHttpInput.Shape.LOGIN)) {
          return input.credentials();
        }
      }).orElseThrow()) {
      binding = grant.session();
      raw = grant.useCredential(String::new);
    }
    var candidate = new BrowserCredentialParser.Candidate(BrowserCredentialParser.Channel.BROWSER_COOKIE,
      binding.digest());
    String mask = csrf
      .presentation(new MockHttpServletRequest("POST", "/internal-fixture"), new MockHttpServletResponse(), candidate)
      .orElseThrow();
    var read = new MockHttpServletRequest("GET", "/api/v1/browser/session");
    read.addHeader("Cookie", BrowserCredentialParser.SESSION_COOKIE + "=" + raw);
    read.addHeader("Sec-Fetch-Site", "same-origin");
    read.addHeader(BrowserCsrfComponents.HEADER, mask);
    var parsed = new BrowserHttpAdmission("https://vault.example.invalid").admit(read);
    assertThat(csrf.verify(read, new MockHttpServletResponse(), parsed.credential().orElseThrow())).isTrue();
    assertThat(resolver.resolve(parsed.credential().orElseThrow().digest(), SessionTransport.BROWSER_COOKIE)
      .map(value -> value.ownerId().equals(bearer.userId())).orElse(false)).isTrue();
    read.removeHeader(BrowserCsrfComponents.HEADER);
    var response = new MockHttpServletResponse();
    assertThat(!csrf.verify(read, response, parsed.credential().orElseThrow()) && response.getStatus() == 403).isTrue();
    assertThat(read.getSession(false) == null).isTrue();
    assertThat(count("auth_sessions")).isEqualTo(2);
    assertThat(count("browser_csrf_sessions")).isEqualTo(1);
  }

  private MockHttpServletRequest httpLogin(Bootstrap boot, String mask) throws Exception {
    var request = request(boot, mask);
    request.setRequestURI("/api/v1/browser/login");
    request.setContentType("application/json");
    request.addHeader("Origin", "https://vault.example.invalid");
    request.addHeader("Sec-Fetch-Site", "same-origin");
    byte[] bytes = new com.fasterxml.jackson.databind.ObjectMapper()
      .writeValueAsBytes(java.util.Map.of("email", email, "password", password));
    try {
      request.setContent(bytes.clone());
    } finally {
      Arrays.fill(bytes, (byte) 0);
    }
    return request;
  }
  private static boolean closed(BrowserSessionGrant grant) {
    try {
      grant.session();
      return false;
    } catch (IllegalStateException failure) {
      return "Browser session credential unavailable".equals(failure.getMessage());
    }
  }
  private static boolean fixedDelivery(Runnable work) {
    try {
      work.run();
      return false;
    } catch (IllegalStateException failure) {
      return "Browser cookie delivery unavailable".equals(failure.getMessage()) && failure.getCause() == null;
    }
  }

  private Bootstrap bootstrap() throws Exception {
    byte[] bytes = new byte[32];
    new java.security.SecureRandom().nextBytes(bytes);
    String raw;
    try {
      raw = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    } finally {
      Arrays.fill(bytes, (byte) 0);
    }
    String digest = SessionTokenDigest.digest(raw);
    var candidate = new BrowserCredentialParser.Candidate(BrowserCredentialParser.Channel.BOOTSTRAP, digest);
    assertThat(csrf.admitBootstrap(new MockHttpServletRequest("POST", "/internal-fixture"), digest,
      "fixture-" + UUID.randomUUID())).isEqualTo(BrowserCsrfState.Admission.ACCEPTED);
    String mask = csrf
      .presentation(new MockHttpServletRequest("POST", "/internal-fixture"), new MockHttpServletResponse(), candidate)
      .orElseThrow();
    return new Bootstrap(raw, mask, candidate);
  }
  private MockHttpServletRequest request(Bootstrap boot, String mask) {
    var request = new MockHttpServletRequest("POST", "/internal-fixture");
    request.addHeader("Cookie", BrowserCredentialParser.BOOTSTRAP_COOKIE + "=" + boot.raw);
    if (mask != null)
      request.addHeader(BrowserCsrfComponents.HEADER, mask);
    return request;
  }
  private BrowserCredentialParser.Candidate candidate(MockHttpServletRequest request) {
    return BrowserCredentialParser
      .parse(Collections.list(request.getHeaders("Authorization")), Collections.list(request.getHeaders("Cookie")))
      .orElseThrow();
  }
  private boolean present(Bootstrap boot) {
    try (var value = state.loadBootstrap(boot.candidate.digest()).orElse(null)) {
      return value != null;
    }
  }
  private int count(String table) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
  }
  private void noEmission(MockHttpServletRequest request, MockHttpServletResponse response) {
    assertThat(request.getSession(false) == null && response.getHeaders("Set-Cookie").isEmpty()).isTrue();
    assertThat("no-store".equals(response.getHeader("Cache-Control"))).isTrue();
  }
  private static boolean fixedGenerationFailure(Runnable work) {
    try {
      work.run();
      return false;
    } catch (RuntimeException failure) {
      return "Browser CSRF mutation requires a writable owner transaction".equals(failure.getMessage());
    }
  }
  private static boolean status(Work work, int status) {
    try {
      work.run();
      return false;
    } catch (Exception failure) {
      return failure instanceof ResponseStatusException response && response.getStatusCode().value() == status;
    }
  }
  @FunctionalInterface
  private interface Work {
    void run() throws Exception;
  }
  private record Bootstrap(String raw, String mask, BrowserCredentialParser.Candidate candidate) {
    @Override
    public String toString() {
      return "SignInBootstrap[redacted]";
    }
  }
}
