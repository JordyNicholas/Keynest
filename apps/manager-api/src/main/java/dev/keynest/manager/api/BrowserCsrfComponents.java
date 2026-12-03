package dev.keynest.manager.api;

import dev.keynest.manager.auth.csrf.BrowserCsrfState;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.io.IOException;
import java.io.NotSerializableException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.security.web.csrf.CsrfFilter;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.security.web.csrf.CsrfTokenRepository;
import org.springframework.security.web.csrf.CsrfTokenRequestHandler;
import org.springframework.security.web.csrf.DeferredCsrfToken;
import org.springframework.security.web.csrf.HttpSessionCsrfTokenRepository;
import org.springframework.security.web.csrf.XorCsrfTokenRequestAttributeHandler;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Unwired edge components only: no filter bean, origin gate, authentication or cookie issuer. */
final class BrowserCsrfComponents {
  static final String HEADER = "X-Keynest-CSRF";
  private final Repository repository;
  private final CsrfTokenRequestHandler handler = new HeaderHandler();
  private final HttpSessionCsrfTokenRepository generator = new HttpSessionCsrfTokenRepository();
  private final CsrfFilter comparison;
  private final BrowserCsrfState state;

  BrowserCsrfComponents(BrowserCsrfState state) {
    this.state = state;
    repository = new Repository(state);
    comparison = new CsrfFilter(repository);
    comparison.setRequestHandler(handler);
    // Every explicit check, including cookie-authorized GET/HEAD, must compare.
    comparison.setRequireCsrfProtectionMatcher(request -> true);
    // Framework exceptions may contain a presented nonce; never propagate or log them.
    comparison.setAccessDeniedHandler((request, response, failure) -> {
    });
  }

  BrowserCsrfState.Admission admitBootstrap(HttpServletRequest request, String digest, String trustedClient) {
    try (var scope = new Scope(request, null)) {
      return state.admitBootstrap(digest, generator.generateToken(scope).getToken().toCharArray(), trustedClient);
    }
  }

  /** Caller must already hold the writable issuance transaction; no account/session is created here. */
  void bindSession(HttpServletRequest request, UUID owner, String digest) {
    state.bindSession(owner, digest, sessionNonce(request));
  }

  /** Clear-only flow: revoke a presented bootstrap; never touches an account session. */
  void removeBootstrap(String digest) {
    state.removeBootstrap(digest);
  }

  /** Lazy managed generation inside admitted issuance. The state port consumes/clears the result. */
  char[] sessionNonce(HttpServletRequest request) {
    if (!TransactionSynchronizationManager.isActualTransactionActive()
      || TransactionSynchronizationManager.isCurrentTransactionReadOnly())
      throw new IllegalStateException("Browser CSRF mutation requires a writable owner transaction");
    char[] expected = null;
    try {
      try (var scope = new Scope(request, null)) {
        expected = generator.generateToken(scope).getToken().toCharArray();
      }
      return expected;
    } catch (RuntimeException failure) {
      if (expected != null)
        java.util.Arrays.fill(expected, '\0');
      throw new IllegalStateException("Browser CSRF generation unavailable");
    }
  }

  Optional<String> presentation(HttpServletRequest request, HttpServletResponse response,
    BrowserCredentialParser.Candidate binding) {
    noStore(response);
    try (var scope = new Scope(request, binding)) {
      CsrfToken token = repository.loadToken(scope);
      if (token == null)
        return Optional.empty();
      handler.handle(scope, response, () -> token);
      String masked = ((CsrfToken) scope.getAttribute(CsrfToken.class.getName())).getToken();
      if (!validHeader(masked))
        throw new IllegalStateException("Browser CSRF presentation unavailable");
      return Optional.of(masked);
    }
  }

  /** Performs comparison only. A true result grants no account identity or handler access. */
  boolean verify(HttpServletRequest request, HttpServletResponse response, BrowserCredentialParser.Candidate binding)
    throws IOException {
    noStore(response);
    boolean[] accepted = {false};
    try (var scope = new Scope(request, binding)) {
      comparison.doFilter(scope, response, (ignoredRequest, ignoredResponse) -> accepted[0] = true);
    } catch (MissingState failure) {
      return refuse(response, 403);
    } catch (RuntimeException | jakarta.servlet.ServletException failure) {
      // No framework/SQL/parameter/request diagnostic escapes this boundary.
      return refuse(response, 503);
    }
    if (accepted[0])
      return true;
    return refuse(response, 403);
  }

  private static boolean refuse(HttpServletResponse response, int status) throws IOException {
    response.setStatus(status);
    response.setContentType("application/json");
    response.getWriter()
      .write(status == 403 ? "{\"error\":\"browser_csrf_required\"}" : "{\"error\":\"browser_csrf_unavailable\"}");
    return false;
  }

  private static void noStore(HttpServletResponse response) {
    response.setHeader("Cache-Control", "no-store");
    response.setHeader("Pragma", "no-cache");
  }

  private static boolean validHeader(String value) {
    if (value == null || value.isEmpty() || value.length() > 512)
      return false;
    for (int i = 0; i < value.length(); i++)
      if (value.charAt(i) < 33 || value.charAt(i) > 126)
        return false;
    return true;
  }

  private static final class HeaderHandler implements CsrfTokenRequestHandler {
    private final XorCsrfTokenRequestAttributeHandler xor = new XorCsrfTokenRequestAttributeHandler();

    @Override
    public void handle(HttpServletRequest request, HttpServletResponse response, Supplier<CsrfToken> token) {
      xor.handle(request, response, token);
    }

    @Override
    public String resolveCsrfTokenValue(HttpServletRequest request, CsrfToken token) {
      Enumeration<String> values = request.getHeaders(HEADER);
      if (values == null || !values.hasMoreElements())
        return null;
      String value = values.nextElement();
      if (values.hasMoreElements() || !validHeader(value))
        return null;
      // A present single header prevents the maintained resolver's parameter fallback.
      return xor.resolveCsrfTokenValue(new HttpServletRequestWrapper(request) {
        @Override
        public String getHeader(String name) {
          return HEADER.equalsIgnoreCase(name) ? value : null;
        }
      }, token);
    }
  }

  /** SPI writes are forbidden: only explicit admitted lifecycle methods above allocate state. */
  static final class Repository implements CsrfTokenRepository {
    private final BrowserCsrfState state;
    Repository(BrowserCsrfState state) {
      this.state = state;
    }

    @Override
    public CsrfToken generateToken(HttpServletRequest request) {
      throw new IllegalStateException("Explicit browser CSRF admission required");
    }
    @Override
    public void saveToken(CsrfToken token, HttpServletRequest request, HttpServletResponse response) {
      throw new IllegalStateException("Explicit browser CSRF lifecycle required");
    }
    @Override
    public CsrfToken loadToken(HttpServletRequest request) {
      if (!(request instanceof Scope scope) || scope.closed)
        throw new IllegalStateException("Open browser CSRF scope required");
      var binding = scope.binding;
      if (binding == null || binding.channel() == BrowserCredentialParser.Channel.BEARER)
        return null;
      var found = binding.channel() == BrowserCredentialParser.Channel.BOOTSTRAP
        ? state.loadBootstrap(binding.digest())
        : state.loadSession(binding.digest());
      if (found.isEmpty())
        return null;
      var token = new ScopedToken(found.get());
      scope.owned.add(found.get());
      return token;
    }
    @Override
    public DeferredCsrfToken loadDeferredToken(HttpServletRequest request, HttpServletResponse response) {
      return new DeferredCsrfToken() {
        private CsrfToken token;
        private boolean loaded;
        @Override
        public CsrfToken get() {
          if (!loaded) {
            token = loadToken(request);
            loaded = true;
          }
          if (token == null)
            throw new MissingState();
          return token;
        }
        @Override
        public boolean isGenerated() {
          get();
          return false;
        }
      };
    }
  }

  private static final class MissingState extends RuntimeException {
    private static final long serialVersionUID = 1L;
    private MissingState() {
      super("Browser CSRF state required");
    }
  }

  private static final class ScopedToken implements CsrfToken {
    private static final long serialVersionUID = 1L;
    private final transient BrowserCsrfState.StoredValue value;
    private ScopedToken(BrowserCsrfState.StoredValue value) {
      this.value = value;
    }
    @Override
    public String getHeaderName() {
      return HEADER;
    }
    @Override
    public String getParameterName() {
      return "_csrf";
    }
    @Override
    public String getToken() {
      return value.useValue(String::new);
    }
    @Override
    public String toString() {
      return "ScopedCsrfToken[redacted]";
    }
    private void writeObject(ObjectOutputStream output) throws IOException {
      throw new NotSerializableException("Browser CSRF state is request scoped");
    }
    private void readObject(ObjectInputStream input) throws IOException {
      throw new NotSerializableException("Browser CSRF state is request scoped");
    }
  }

  /** Comparison is isolated from dispatch/skip attributes and URL diagnostics; downstream receives the original request. */
  static final class Scope extends HttpServletRequestWrapper implements AutoCloseable {
    private final BrowserCredentialParser.Candidate binding;
    private final Map<String, Object> attributes = new HashMap<>();
    private final List<BrowserCsrfState.StoredValue> owned = new ArrayList<>();
    private boolean closed;
    Scope(HttpServletRequest request, BrowserCredentialParser.Candidate binding) {
      super(request);
      this.binding = binding;
    }
    @Override
    public Object getAttribute(String name) {
      return attributes.get(name);
    }
    @Override
    public Enumeration<String> getAttributeNames() {
      return Collections.enumeration(attributes.keySet());
    }
    @Override
    public void setAttribute(String name, Object value) {
      if (value == null)
        attributes.remove(name);
      else
        attributes.put(name, value);
    }
    @Override
    public void removeAttribute(String name) {
      attributes.remove(name);
    }
    @Override
    public DispatcherType getDispatcherType() {
      return DispatcherType.REQUEST;
    }
    @Override
    public String getRequestURI() {
      return "/";
    }
    @Override
    public String getContextPath() {
      return "";
    }
    @Override
    public String getServletPath() {
      return "/";
    }
    @Override
    public String getPathInfo() {
      return null;
    }
    @Override
    public String getQueryString() {
      return null;
    }
    @Override
    public String getScheme() {
      return "https";
    }
    @Override
    public String getServerName() {
      return "csrf.invalid";
    }
    @Override
    public int getServerPort() {
      return 443;
    }
    @Override
    public StringBuffer getRequestURL() {
      return new StringBuffer("https://csrf.invalid/");
    }
    @Override
    public HttpSession getSession() {
      throw new IllegalStateException("Servlet session forbidden");
    }
    @Override
    public HttpSession getSession(boolean create) {
      return getSession();
    }
    @Override
    public String getParameter(String name) {
      return null;
    }
    @Override
    public String[] getParameterValues(String name) {
      return null;
    }
    @Override
    public Enumeration<String> getParameterNames() {
      return Collections.emptyEnumeration();
    }
    @Override
    public Map<String, String[]> getParameterMap() {
      return Map.of();
    }
    @Override
    public void close() {
      owned.forEach(BrowserCsrfState.StoredValue::close);
      owned.clear();
      attributes.clear();
      closed = true;
    }
  }
}
