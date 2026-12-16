package dev.keynest.manager.auth;

import dev.keynest.manager.auth.secondfactor.SecondFactorService;
import dev.keynest.manager.security.PasswordHashingService;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BiFunction;

@Service
public class AuthService {

  static final int MIN_MASTER_PASSWORD_LENGTH = 15;

  private final UserAccountRepository users;
  private final AuthSessionRepository sessions;
  private final EntityManager em;
  private final PasswordHashingService passwords;
  private final String missingAccountHash;
  private final LoginAttemptLimiter loginAttempts;
  /** Absent only in unit harnesses that construct the service without the second factor. */
  private final SecondFactorService secondFactors;

  /** Without the second factor: unit harnesses only. */
  public AuthService(UserAccountRepository users, AuthSessionRepository sessions, PasswordHashingService passwords,
    LoginAttemptLimiter loginAttempts, EntityManager em) {
    this(users, sessions, passwords, loginAttempts, em, null);
  }

  @Autowired
  public AuthService(UserAccountRepository users, AuthSessionRepository sessions, PasswordHashingService passwords,
    LoginAttemptLimiter loginAttempts, EntityManager em, SecondFactorService secondFactors) {
    this.secondFactors = secondFactors;
    this.users = users;
    this.sessions = sessions;
    this.passwords = passwords;
    this.loginAttempts = loginAttempts;
    this.em = em;
    // Non-account work target, prepared once before serving requests. Its
    // input is not a credential; a missing account can never issue a session.
    this.missingAccountHash = passwords.hash(PasswordHashingService.Work.startup(),
      "keynest missing-account verification");
  }

  /** Sign-in without a resolved client; all such callers share one unknown client bucket. */
  @Transactional
  public AuthResponse login(String email, String password) {
    return login(email, password, LoginAttemptLimiter.UNKNOWN_CLIENT);
  }

  /**
   * Password sign-in for an account without a second factor. An account with one gets the generic 401 here; the
   * sign-in route uses {@link #signIn} instead, which answers with a challenge.
   */
  @Transactional
  public AuthResponse login(String email, String password, String client) {
    if (signIn(email, password, client) instanceof AuthResponse response)
      return response;
    throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "invalid credentials");
  }

  /**
   * Password sign-in (ADR-0029). With the second factor on, a correct password issues no session: it returns a
   * five-minute challenge bound to this transport and the current password hash, and the sign-in attempt neither
   * counts as a failure nor resets earlier failures until the code is right.
   */
  @Transactional
  public SignInResult signIn(String email, String password, String client) {
    return withVerifiedSignIn(email, password, client, (ownerId, verifiedHash) -> {
      UserAccount current = users.findForPolicyUpdate(ownerId)
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED, "invalid credentials"));
      em.refresh(current, LockModeType.PESSIMISTIC_WRITE);
      if (!verifiedHash.equals(current.getPasswordHash()) || !current.isActivationEligible())
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "invalid credentials");
      if (secondFactors != null && secondFactors.requiredFor(ownerId)) {
        var challenge = secondFactors.issueChallenge(ownerId, SessionTransport.BEARER, current.getPasswordHash());
        return (SignInResult) new SecondFactorRequired(challenge.challenge(), challenge.expiresAt());
      }
      return (SignInResult) issueSession(current);
    });
  }

  /** Internal synchronous callback only. Callers repeat fresh owner/hash checks before issuing authority. */
  public <T> T withVerifiedSignIn(String email, String password, BiFunction<UUID, String, T> issue) {
    return withVerifiedSignIn(email, password, LoginAttemptLimiter.UNKNOWN_CLIENT, issue);
  }

  /** Internal synchronous callback only. Callers repeat fresh owner/hash checks before issuing authority. */
  public <T> T withVerifiedSignIn(String email, String password, String client, BiFunction<UUID, String, T> issue) {
    if (issue == null)
      throw new IllegalArgumentException("Sign-in callback required");
    String normalized = normalizeEmail(email);
    if (normalized.isEmpty() || normalized.length() > UserAccount.EMAIL_MAX_LENGTH || password == null
      || password.isBlank())
      throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "invalid credentials");
    try (var attempt = loginAttempts.begin(normalized, client)) {
      UserAccount user = users.findByEmailIgnoreCase(normalized).orElse(null);
      String verifiedHash = user == null ? missingAccountHash : user.getPasswordHash();
      boolean verified = passwords.verify(PasswordHashingService.Work.anonymous(client), password, verifiedHash);
      if (user == null || !verified || !user.isActivationEligible()) {
        attempt.failed();
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "invalid credentials");
      }
      T result = issue.apply(user.getId(), verifiedHash);
      // A second-factor challenge is not a finished sign-in: the attempt closes without a verdict, so it neither
      // counts nor clears earlier failures. The code step reports its own verdict.
      if (!(result instanceof SecondFactorRequired))
        attempt.succeeded();
      return result;
    }
  }

  private static String normalizeEmail(String email) {
    return email == null ? "" : email.trim().toLowerCase(Locale.ROOT);
  }

  @Transactional(readOnly = true)
  public UserAccount requireUser(String authorizationHeader) {
    String token = extractToken(authorizationHeader);
    AuthSession session = sessions.findByTokenDigest(SessionTokenDigest.digest(token)).filter(AuthSession::isBearer)
      .orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED, "invalid session"));
    if (session.isExpired(Instant.now())) {
      throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "session expired");
    }
    return users.findById(session.getUserId()).filter(UserAccount::isActivationEligible)
      .orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED, "user missing"));
  }

  @Transactional(timeout = 10)
  public void logout(String authorizationHeader) {
    if (authorizationHeader == null || authorizationHeader.isBlank()) {
      return;
    }
    String digest = SessionTokenDigest.digest(extractToken(authorizationHeader));
    sessions.findByTokenDigest(digest).filter(AuthSession::isBearer).ifPresent(session -> {
      // All current authority-revoking writers share the owner-first verification ordering.
      users.findForPolicyUpdate(session.getUserId()).ifPresent(owner -> {
        em.refresh(owner, LockModeType.PESSIMISTIC_WRITE);
        sessions.deleteBearerByTokenDigest(digest);
      });
    });
  }

  /**
   * Revokes exactly the acting browser cookie session (and, by cascade, its CSRF binding) under the owner lock. The
   * caller has already resolved the session freshly and verified its CSRF presentation.
   */
  @Transactional(timeout = 10)
  public void logoutBrowser(AuthenticatedSession acting) {
    if (acting == null || acting.transport() != SessionTransport.BROWSER_COOKIE)
      throw new IllegalArgumentException("Browser session required");
    users.findForPolicyUpdate(acting.ownerId()).ifPresent(owner -> {
      em.refresh(owner, LockModeType.PESSIMISTIC_WRITE);
      sessions.deleteBrowserByTokenDigest(acting.digest());
    });
  }

  /** Identity metadata for a freshly resolved session; never includes credentials. */
  @Transactional(readOnly = true, timeout = 10)
  public Optional<UserAccount> account(UUID owner) {
    return users.findById(owner);
  }

  private AuthResponse issueSession(UserAccount user) {
    return AuthSessionIssuer.issue(user, sessions);
  }

  /** The stored digest of the bearer token in an Authorization header; the token itself goes no further. */
  public static String bearerDigest(String authorizationHeader) {
    return SessionTokenDigest.digest(extractToken(authorizationHeader));
  }

  static String extractToken(String authorizationHeader) {
    if (authorizationHeader == null || authorizationHeader.isBlank()) {
      throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "missing bearer token");
    }
    String value = authorizationHeader.trim();
    if (value.regionMatches(true, 0, "Bearer ", 0, 7)) {
      value = value.substring(7).trim();
    }
    if (value.isEmpty()) {
      throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "missing bearer token");
    }
    return value;
  }

  /** What a correct password yields: a session, or a challenge for the second step. */
  public sealed interface SignInResult permits AuthResponse, SecondFactorRequired {
  }

  public record AuthResponse(UUID userId, String email, String token, Instant expiresAt) implements SignInResult {
    @Override
    public String toString() {
      return "AuthResponse[userId=" + userId + ", token=redacted, expiresAt=" + expiresAt + "]";
    }
  }

  /** The challenge is a bearer of the password step's success for five minutes; it is never logged. */
  public record SecondFactorRequired(String challenge, Instant expiresAt) implements SignInResult {
    public boolean secondFactorRequired() {
      return true;
    }

    @Override
    public String toString() {
      return "SecondFactorRequired[challenge=redacted, expiresAt=" + expiresAt + "]";
    }
  }
}
