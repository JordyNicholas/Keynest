package dev.keynest.manager.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.keynest.manager.auth.AuthService;
import dev.keynest.manager.auth.PasswordChangeService;
import dev.keynest.manager.auth.SessionRevocationService;
import dev.keynest.manager.auth.AuthenticatedSession;
import dev.keynest.manager.auth.AuthenticatedSessionResolver;
import dev.keynest.manager.auth.BrowserUnlockService;
import dev.keynest.manager.auth.OwnerSessionProof;
import dev.keynest.manager.auth.secondfactor.PasskeyService;
import dev.keynest.manager.auth.secondfactor.SecondFactorFailure;
import dev.keynest.manager.auth.secondfactor.SecondFactorService;
import dev.keynest.manager.security.SecurityEventLogger;
import dev.keynest.manager.auth.SessionTokenDigest;
import dev.keynest.manager.auth.csrf.BrowserCsrfState;
import dev.keynest.manager.http.ClientIpResolver;
import dev.keynest.manager.security.PasswordHashingService;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import dev.keynest.manager.auth.BrowserSessionGrant;
import dev.keynest.manager.auth.BrowserSessionTransactions;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.server.ResponseStatusException;

/**
 * The browser cookie lifecycle edge (#413): bootstrap, sign-in, session discovery and sign-out. Registered only when
 * the operator enables browser sessions. Every request passes the accepted admission (exact path/method, Origin,
 * Fetch Metadata, framing, strict credential parsing) before CSRF comparison, bounded body reading and use-case work.
 * Responses never contain a cookie credential; identity responses are no-store and carry only a masked CSRF value.
 * Logout-all and password replacement (#413 slice 8c) need the session, CSRF and the current password. In clear-only mode (issuance
 * disabled, rollback origin still configured) the filter is registered for {@code /clear} alone.
 */
final class BrowserLifecycleFilter extends OncePerRequestFilter {
  static final String PREFIX = "/api/v1/browser/";
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final SecureRandom RANDOM = new SecureRandom();
  private static final int BOOTSTRAP_SECONDS = 300;
  private final BrowserHttpAdmission admission;
  private final BrowserCsrfComponents csrf;
  private final BrowserSignInComponents signIns;
  private final AuthenticatedSessionResolver sessions;
  private final AuthService accounts;
  private final ClientIpResolver clients;
  private final PasswordChangeService passwords;
  private final SessionRevocationService revocations;
  private final BrowserUnlockService unlocks;
  private final PasskeyService passkeys;
  private final OwnerSessionProof proof;

  BrowserLifecycleFilter(BrowserHttpAdmission admission, BrowserCsrfComponents csrf, BrowserSignInComponents signIns,
    AuthenticatedSessionResolver sessions, AuthService accounts, ClientIpResolver clients) {
    this(admission, csrf, signIns, sessions, accounts, clients, null, null, null, null, null);
  }

  BrowserLifecycleFilter(BrowserHttpAdmission admission, BrowserCsrfComponents csrf, BrowserSignInComponents signIns,
    AuthenticatedSessionResolver sessions, AuthService accounts, ClientIpResolver clients,
    PasswordChangeService passwords, SessionRevocationService revocations) {
    this(admission, csrf, signIns, sessions, accounts, clients, passwords, revocations, null, null, null);
  }

  /**
   * Full lifecycle (#413 slice 8c, ADR-0033 §2, ADR-0034 §5): also password replacement, sign-out of every session,
   * unlock and the passkey check.
   */
  BrowserLifecycleFilter(BrowserHttpAdmission admission, BrowserCsrfComponents csrf, BrowserSignInComponents signIns,
    AuthenticatedSessionResolver sessions, AuthService accounts, ClientIpResolver clients,
    PasswordChangeService passwords, SessionRevocationService revocations, BrowserUnlockService unlocks,
    PasskeyService passkeys, OwnerSessionProof proof) {
    this.passkeys = passkeys;
    this.proof = proof;
    this.unlocks = unlocks;
    this.passwords = passwords;
    this.revocations = revocations;
    this.admission = admission;
    this.csrf = csrf;
    this.signIns = signIns;
    this.sessions = sessions;
    this.accounts = accounts;
    this.clients = clients;
  }

  @Override
  protected boolean shouldNotFilterErrorDispatch() {
    return false;
  }

  @Override
  protected boolean shouldNotFilterAsyncDispatch() {
    return false;
  }

  @Override
  protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
    throws ServletException, IOException {
    // Never fall through to MVC or bearer authentication for a browser lifecycle path.
    noStore(response);
    try {
      var admitted = admission.admit(request);
      switch (admitted.operation()) {
        case BOOTSTRAP -> bootstrap(request, response, admitted.credential());
        case LOGIN -> login(request, response, admitted.credential().orElseThrow());
        case LOGIN_SECOND_FACTOR -> loginSecondFactor(request, response, admitted.credential().orElseThrow());
        case SESSION -> session(request, response, admitted.credential().orElseThrow());
        case LOGOUT -> logout(request, response, admitted.credential().orElseThrow());
        case CLEAR -> clear(request, response, admitted.credential());
        case LOGOUT_ALL -> {
          if (revocations == null)
            refuse(response, 404);
          else
            logoutAll(request, response, admitted.credential().orElseThrow());
        }
        case UNLOCK -> {
          if (unlocks == null)
            refuse(response, 404);
          else
            unlock(request, response, admitted.credential().orElseThrow());
        }
        case PASSKEY_CHECK -> {
          if (passkeys == null || proof == null || !passkeys.available())
            refuse(response, 404);
          else
            passkeyCheck(request, response, admitted.credential().orElseThrow());
        }
        case PASSWORD -> {
          if (passwords == null)
            refuse(response, 404);
          else
            password(request, response, admitted.credential().orElseThrow());
        }
      }
    } catch (ResponseStatusException refused) {
      int status = refused.getStatusCode().value();
      String retry = refused.getHeaders().getFirst("Retry-After");
      // Only a bounded number of seconds is forwarded (sign-in throttling); never any other refusal detail.
      if (status == 429 && retry != null && retry.matches("[1-9][0-9]{0,5}"))
        response.setHeader("Retry-After", retry);
      refuse(response, status);
    } catch (RuntimeException failure) {
      // No framework, SQL or credential diagnostic escapes this boundary.
      refuse(response, 503);
    }
  }

  private void bootstrap(HttpServletRequest request, HttpServletResponse response,
    Optional<BrowserCredentialParser.Candidate> credential) throws IOException {
    readEmpty(request);
    if (credential.isPresent()
      && credential.orElseThrow().channel() == BrowserCredentialParser.Channel.BROWSER_COOKIE) {
      var candidate = credential.orElseThrow();
      var live = BrowserSessionResolver.resolve(candidate, sessions);
      if (live.isEmpty()) {
        staleSession(response);
        return;
      }
      var masked = csrf.presentation(request, response, candidate);
      if (masked.isEmpty()) {
        refuse(response, 503);
        return;
      }
      identity(response, live.orElseThrow(), masked.orElseThrow());
      return;
    }
    if (credential.isPresent()) {
      // Reuse an eligible bootstrap: a fresh masked presentation of the same expected value, no new state.
      var existing = csrf.presentation(request, response, credential.orElseThrow());
      if (existing.isPresent()) {
        anonymous(response, existing.orElseThrow());
        return;
      }
    }
    char[] raw = fresh();
    String digest;
    BrowserCsrfState.Admission result;
    try {
      digest = SessionTokenDigest.digest(new String(raw));
      result = csrf.admitBootstrap(request, digest, clients.resolve(request));
    } catch (RuntimeException failure) {
      Arrays.fill(raw, '\0');
      throw failure;
    }
    switch (result) {
      case ACCEPTED -> {
        BrowserCookieWriter.bootstrap(response, raw, BOOTSTRAP_SECONDS);
        var masked = csrf.presentation(request, response,
          new BrowserCredentialParser.Candidate(BrowserCredentialParser.Channel.BOOTSTRAP, digest));
        if (masked.isEmpty())
          refuse(response, 503);
        else
          anonymous(response, masked.orElseThrow());
      }
      case CLIENT_LIMIT, GLOBAL_LIMIT -> {
        Arrays.fill(raw, '\0');
        response.setHeader("Retry-After", "60");
        refuse(response, 429);
      }
      default -> {
        Arrays.fill(raw, '\0');
        refuse(response, 503);
      }
    }
  }

  private void login(HttpServletRequest request, HttpServletResponse response,
    BrowserCredentialParser.Candidate credential) throws IOException {
    if (credential.channel() == BrowserCredentialParser.Channel.BROWSER_COOKIE) {
      // Account switching starts with explicit sign-out; a stale cookie is cleared, never promoted.
      if (BrowserSessionResolver.resolve(credential, sessions).isPresent())
        refuse(response, 409);
      else
        staleSession(response);
      return;
    }
    BrowserHttpInput[] input = new BrowserHttpInput[1];
    try {
      Optional<BrowserSessionGrant> grant;
      try {
        grant = signIns.signInForBootstrap(request, response, credential, () -> {
          input[0] = BrowserHttpInput.read(request, BrowserHttpInput.Shape.LOGIN);
          return input[0].credentials();
        });
      } catch (BrowserSessionTransactions.SecondFactorRequired required) {
        // ADR-0029 §3: the password was right and the account has a second factor. No cookie is issued; the browser
        // gets the committed challenge and keeps its bootstrap for the code step.
        if (!response.isCommitted()) {
          response.resetBuffer();
          // The bootstrap row was renewed with the challenge; renew the cookie's Max-Age to match.
          BrowserCredentialParser.bootstrapValue(Collections.list(request.getHeaders("Cookie")), credential)
            .ifPresent(value -> BrowserCookieWriter.bootstrap(response, value, required.bootstrapSeconds()));
          var body = new LinkedHashMap<String, Object>();
          body.put("secondFactorRequired", true);
          body.put("challenge", required.challenge().challenge());
          body.put("expiresAt", required.challenge().expiresAt().toString());
          // ADR-0034 §5: passkey request options for this same step, and whether a code will be refused.
          if (required.challenge().passkeyOptions() != null)
            body.put("passkey", required.challenge().passkeyOptions());
          if (required.challenge().passkeyRequired())
            body.put("passkeyRequired", true);
          write(response, 200, body);
        }
        return;
      }
      if (grant.isEmpty())
        return; // CSRF or body refusal already written with a fixed body.
      signedInWith(request, response, grant.orElseThrow());
    } finally {
      if (input[0] != null)
        input[0].close();
    }
  }

  /**
   * The browser code step (ADR-0029 §3): the same bootstrap credential and CSRF as the password step, then the
   * challenge with exactly one of a code and a recovery code. Every refusal is the generic 401.
   */
  private void loginSecondFactor(HttpServletRequest request, HttpServletResponse response,
    BrowserCredentialParser.Candidate credential) throws IOException {
    if (credential.channel() == BrowserCredentialParser.Channel.BROWSER_COOKIE) {
      if (BrowserSessionResolver.resolve(credential, sessions).isPresent())
        refuse(response, 409);
      else
        staleSession(response);
      return;
    }
    var completed = signIns.completeSecondFactor(request, response, credential);
    if (completed.isEmpty())
      return; // CSRF or body refusal already written with a fixed body.
    if (completed.orElseThrow().recoveryCodeUsed())
      request.setAttribute(SecurityEventFilter.RECOVERY_CODE_USED, Boolean.TRUE);
    if (completed.orElseThrow().method() == SecondFactorService.Method.PASSKEY)
      request.setAttribute(SecurityEventFilter.ACTION, SecurityEventLogger.Action.AUTH_SECOND_FACTOR_PASSKEY);
    signedInWith(request, response, completed.orElseThrow().grant());
  }

  /** Writes the committed session's cookie and answers with its identity and masked CSRF value. */
  private void signedInWith(HttpServletRequest request, HttpServletResponse response, BrowserSessionGrant grant)
    throws IOException {
    var issued = BrowserCookieWriter.session(response, grant);
    // The sign-in finished, so its event names the account and Recent activity lists it.
    signedIn(request, issued);
    var masked = csrf.presentation(request, response,
      new BrowserCredentialParser.Candidate(BrowserCredentialParser.Channel.BROWSER_COOKIE, issued.digest()));
    if (masked.isEmpty()) {
      // The session committed; discovery through bootstrap recovers the presentation.
      refuse(response, 503);
      return;
    }
    identity(response, issued, masked.orElseThrow());
  }

  private void session(HttpServletRequest request, HttpServletResponse response,
    BrowserCredentialParser.Candidate credential) throws IOException {
    var live = BrowserSessionResolver.resolve(credential, sessions);
    if (live.isEmpty()) {
      refuse(response, 401);
      return;
    }
    if (!csrf.verify(request, response, credential))
      return;
    signedIn(request, live.orElseThrow());
    identity(response, live.orElseThrow(), null);
  }

  private void logout(HttpServletRequest request, HttpServletResponse response,
    BrowserCredentialParser.Candidate credential) throws IOException {
    var live = BrowserSessionResolver.resolve(credential, sessions);
    if (live.isEmpty()) {
      refuse(response, 401);
      return;
    }
    if (!csrf.verify(request, response, credential))
      return;
    signedIn(request, live.orElseThrow());
    readEmpty(request);
    accounts.logoutBrowser(live.orElseThrow());
    BrowserCookieWriter.expire(response);
    response.setStatus(204);
  }

  /**
   * Sign out every session of the owner (#413 slice 8c): current session, CSRF and exact Origin (admission), plus the
   * current password. Revokes all transports under fresh owner-locked checks, then expires this browser's cookies.
   * An uncertain outcome is never replayed automatically.
   */
  private void logoutAll(HttpServletRequest request, HttpServletResponse response,
    BrowserCredentialParser.Candidate credential) throws IOException {
    var live = BrowserSessionResolver.resolve(credential, sessions);
    if (live.isEmpty()) {
      refuse(response, 401);
      return;
    }
    if (!csrf.verify(request, response, credential))
      return;
    signedIn(request, live.orElseThrow());
    try (var input = BrowserHttpInput.read(request, BrowserHttpInput.Shape.REVOKE)) {
      // Consumes and clears the password on every exit.
      revocations.revokeAuthenticated(live.orElseThrow(), input.value("currentPassword"));
    } catch (ResponseStatusException refused) {
      if (passwordRefused(response, refused))
        return;
      throw refused;
    }
    BrowserCookieWriter.expire(response);
    response.setStatus(204);
  }

  /**
   * Replace the password (#413 slice 8c): current session, CSRF, exact Origin, current and new password. Atomically
   * replaces the hash, revokes every prior session and binding, and issues a fresh cookie session with a new CSRF
   * binding; the response carries identity and CSRF metadata only, never a bearer.
   */
  private void password(HttpServletRequest request, HttpServletResponse response,
    BrowserCredentialParser.Candidate credential) throws IOException {
    var live = BrowserSessionResolver.resolve(credential, sessions);
    if (live.isEmpty()) {
      refuse(response, 401);
      return;
    }
    if (!csrf.verify(request, response, credential))
      return;
    signedIn(request, live.orElseThrow());
    AuthenticatedSession issued;
    try (var input = BrowserHttpInput.read(request, BrowserHttpInput.Shape.PASSWORD)) {
      var grant = passwords.changeBrowser(live.orElseThrow(), input.value("currentPassword"),
        input.value("newPassword"), () -> csrf.sessionNonce(request));
      issued = BrowserCookieWriter.session(response, grant);
    } catch (ResponseStatusException refused) {
      if (passwordRefused(response, refused))
        return;
      throw refused;
    }
    var masked = csrf.presentation(request, response,
      new BrowserCredentialParser.Candidate(BrowserCredentialParser.Channel.BROWSER_COOKIE, issued.digest()));
    if (masked.isEmpty()) {
      // The replacement committed; discovery through bootstrap recovers the presentation.
      refuse(response, 503);
      return;
    }
    identity(response, issued, masked.orElseThrow());
  }

  /**
   * ADR-0033 §2: the session, CSRF, exact Origin and the current password (and a code with two-step sign-in on) start
   * this session's reveal count over. Answers 204; a wrong password 403 {@code browser_password_incorrect}, a missing or
   * wrong code 403 {@code browser_code_incorrect}; nothing else changes.
   */
  private void unlock(HttpServletRequest request, HttpServletResponse response,
    BrowserCredentialParser.Candidate credential) throws IOException {
    var live = BrowserSessionResolver.resolve(credential, sessions);
    if (live.isEmpty()) {
      refuse(response, 401);
      return;
    }
    if (!csrf.verify(request, response, credential))
      return;
    signedIn(request, live.orElseThrow());
    try (var input = BrowserHttpInput.read(request, BrowserHttpInput.Shape.UNLOCK)) {
      var method = unlocks.unlock(live.orElseThrow(), input.value("currentPassword"), input.optional("code"),
        input.optional("recoveryCode"), input.optional("passkey"));
      if (method == SecondFactorService.Method.PASSKEY)
        request.setAttribute(SecurityEventFilter.ACTION, SecurityEventLogger.Action.BROWSER_UNLOCK_PASSKEY);
      else if (method == SecondFactorService.Method.RECOVERY_CODE)
        request.setAttribute(SecurityEventFilter.ACTION, SecurityEventLogger.Action.BROWSER_UNLOCK_RECOVERY_CODE);
    } catch (ResponseStatusException refused) {
      if (passwordRefused(response, refused))
        return;
      throw refused;
    } catch (SecondFactorFailure failure) {
      switch (failure.code()) {
        case SECOND_FACTOR_CODE_INVALID -> write(response, 403, Map.of("error", "browser_code_incorrect"));
        case SECOND_FACTOR_CODES_CLOSED -> write(response, 403, Map.of("error", "browser_codes_closed"));
        case PASSKEY_INVALID -> write(response, 403, Map.of("error", "browser_passkey_incorrect"));
        case SECOND_FACTOR_PASSKEY_REQUIRED -> write(response, 403, Map.of("error", "browser_passkey_required"));
        case SECOND_FACTOR_INVALID_REQUEST -> refuse(response, 400);
        case SECOND_FACTOR_SESSION_REQUIRED -> refuse(response, 401);
        default -> refuse(response, 503);
      }
      return;
    }
    response.setStatus(204);
  }

  /**
   * ADR-0034 §5: passkey request options for one later step of this session (unlock, adding a passkey, the switch, new
   * recovery codes, turning two-step sign-in off). Session, CSRF and exact Origin; the challenge is bound to this
   * session, the step and the current password. 404 when passkeys are off, 409 with no passkey or two-step sign-in off.
   */
  private void passkeyCheck(HttpServletRequest request, HttpServletResponse response,
    BrowserCredentialParser.Candidate credential) throws IOException {
    var live = BrowserSessionResolver.resolve(credential, sessions);
    if (live.isEmpty()) {
      refuse(response, 401);
      return;
    }
    if (!csrf.verify(request, response, credential))
      return;
    AuthenticatedSession acting = live.orElseThrow();
    signedIn(request, acting);
    Map<String, Object> options;
    try (var input = BrowserHttpInput.read(request, BrowserHttpInput.Shape.PASSKEY_CHECK)) {
      String verified = proof.readCurrentHash(acting);
      options = passkeys.check(acting.ownerId(), acting.digest(), input.optional("purpose"), () -> {
        if (!proof.current(acting, verified))
          throw new SecondFactorFailure(SecondFactorFailure.Code.SECOND_FACTOR_SESSION_REQUIRED);
      });
    } catch (SecondFactorFailure failure) {
      switch (failure.code()) {
        case SECOND_FACTOR_INVALID_REQUEST -> refuse(response, 400);
        case SECOND_FACTOR_SESSION_REQUIRED -> refuse(response, 401);
        case PASSKEY_UNAVAILABLE -> refuse(response, 404);
        case SECOND_FACTOR_NOT_ON, PASSKEY_NONE -> write(response, 409, Map.of("error", "browser_passkey_none"));
        default -> refuse(response, 503);
      }
      return;
    }
    write(response, 200, Map.of("passkey", options));
  }

  /**
   * Clear-only cleanup (#413 slice 5): revokes a presented bootstrap and expires both exact cookie tuples. It never
   * allocates state or grants identity, and it refuses a live session (409), which must use CSRF-protected logout.
   */
  private void clear(HttpServletRequest request, HttpServletResponse response,
    Optional<BrowserCredentialParser.Candidate> credential) throws IOException {
    readEmpty(request);
    if (credential.isPresent()) {
      var candidate = credential.orElseThrow();
      if (candidate.channel() == BrowserCredentialParser.Channel.BROWSER_COOKIE) {
        if (BrowserSessionResolver.resolve(candidate, sessions).isPresent()) {
          refuse(response, 409);
          return;
        }
      } else {
        csrf.removeBootstrap(candidate.digest());
      }
    }
    BrowserCookieWriter.expire(response);
    response.setStatus(204);
  }

  private static void readEmpty(HttpServletRequest request) {
    try (var ignored = BrowserHttpInput.read(request, BrowserHttpInput.Shape.EMPTY)) {
      // Strictly an empty JSON object; anything else was refused by the reader.
    }
  }

  /**
   * ADR-0027 §7: once the cookie session and CSRF check pass, or a sign-in has issued its session, this request is
   * signed in, so its security event names the session's owner. Central authentication never sees these paths.
   */
  private static void signedIn(HttpServletRequest request, AuthenticatedSession session) {
    request.setAttribute(SecurityEventFilter.ACTOR, session.ownerId());
  }

  /** A session cookie that no longer resolves: refuse and expire the dead cookie tuple; no authority existed. */
  private static void staleSession(HttpServletResponse response) throws IOException {
    BrowserCookieWriter.expire(response);
    refuse(response, 401);
  }

  private static char[] fresh() {
    byte[] bytes = new byte[32];
    RANDOM.nextBytes(bytes);
    try {
      return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes).toCharArray();
    } finally {
      Arrays.fill(bytes, (byte) 0);
    }
  }

  private static void anonymous(HttpServletResponse response, String masked) throws IOException {
    var body = new LinkedHashMap<String, Object>();
    body.put("authenticated", false);
    body.put("csrf", masked);
    write(response, 200, body);
  }

  private void identity(HttpServletResponse response, AuthenticatedSession session, String masked) throws IOException {
    var account = accounts.account(session.ownerId());
    if (account.isEmpty()) {
      refuse(response, 401);
      return;
    }
    var body = new LinkedHashMap<String, Object>();
    body.put("authenticated", true);
    body.put("userId", account.orElseThrow().getId().toString());
    body.put("email", account.orElseThrow().getEmail());
    body.put("emailVerified", account.orElseThrow().isEmailVerified());
    body.put("expiresAt", session.expiresAt().toString());
    if (masked != null)
      body.put("csrf", masked);
    write(response, 200, body);
  }

  /**
   * Fixed bodies for the refusals a password operation itself raises before anything commits: a failed current-password
   * proof (told apart from a CSRF/Origin refusal) and password-hashing capacity (told apart from an uncertain 503).
   * Only the hashing service's own capacity refusal is "busy"; any other 503 may follow a commit and stays
   * {@code browser_unavailable}.
   */
  private static boolean passwordRefused(HttpServletResponse response, ResponseStatusException refused)
    throws IOException {
    int status = refused.getStatusCode().value();
    boolean busy = PasswordHashingService.isBusy(refused);
    if ((status != 403 && !busy) || response.isCommitted())
      return false;
    response.resetBuffer();
    write(response, status, Map.of("error", busy ? "browser_password_busy" : "browser_password_incorrect"));
    return true;
  }

  private static void refuse(HttpServletResponse response, int status) throws IOException {
    if (response.isCommitted())
      return;
    response.setStatus(status);
    response.setContentType("application/json");
    response.resetBuffer();
    response.getWriter().write(JSON.writeValueAsString(Map.of("error", switch (status) {
      case 401 -> "browser_session_required";
      case 403 -> "browser_request_forbidden";
      case 409 -> "browser_session_active";
      case 429 -> "browser_rate_limited";
      case 503 -> "browser_unavailable";
      default -> "browser_request_refused";
    })));
  }

  private static void write(HttpServletResponse response, int status, Map<String, Object> body) throws IOException {
    response.setStatus(status);
    response.setContentType("application/json");
    response.getWriter().write(JSON.writeValueAsString(body));
  }

  private static void noStore(HttpServletResponse response) {
    response.setHeader("Cache-Control", "no-store");
    response.setHeader("Pragma", "no-cache");
  }
}
