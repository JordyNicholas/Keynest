package dev.keynest.manager.api;

import dev.keynest.manager.auth.AuthService;
import dev.keynest.manager.auth.AuthenticatedSession;
import dev.keynest.manager.auth.OwnerSessionProof;
import dev.keynest.manager.auth.RequestOwner;
import dev.keynest.manager.auth.SecondFactorSignIn;
import dev.keynest.manager.auth.UserAccount;
import dev.keynest.manager.auth.secondfactor.SecondFactorFailure;
import dev.keynest.manager.auth.secondfactor.SecondFactorService;
import dev.keynest.manager.http.ApiPaths;
import dev.keynest.manager.http.BoundedJsonBody;
import dev.keynest.manager.http.ClientIpResolver;
import dev.keynest.manager.http.SecretBody;
import dev.keynest.manager.security.PasswordHashingService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import static dev.keynest.manager.auth.secondfactor.SecondFactorFailure.Code.*;

/**
 * The owner's authenticator-app second factor (ADR-0029) and the code step of a bearer sign-in. Account routes take a
 * bearer or a CSRF-checked browser session; every route that changes the factor re-checks the account password and,
 * inside the changing transaction, that the same session and password are still current. Every answer is no-store.
 */
@RestController
public class SecondFactorController {
  /** A password may hold 32768 characters, some of them escaped, as at sign-in (#405). */
  static final int MAX_BYTES = 400 * 1024;
  private static final int PASSWORD_MAX = 32768;
  private static final int CODE_MAX = 16;
  private static final int RECOVERY_CODE_MAX = 64;
  private static final int CHALLENGE_MAX = 64;
  /** A passkey response (ADR-0034): the JSON of {@code PublicKeyCredential.toJSON()}, sent as one string. */
  static final int PASSKEY_MAX = 16 * 1024;

  private final AuthService auth;
  private final PasswordHashingService passwords;
  private final OwnerSessionProof proof;
  private final SecondFactorService secondFactors;
  private final SecondFactorSignIn signIn;
  private final ClientIpResolver clients;
  private final boolean setupEnabled;

  public SecondFactorController(AuthService auth, PasswordHashingService passwords, OwnerSessionProof proof,
    SecondFactorService secondFactors, SecondFactorSignIn signIn, ClientIpResolver clients,
    @Value("${keynest.second-factor.setup-enabled:true}") boolean setupEnabled) {
    this.auth = auth;
    this.passwords = passwords;
    this.proof = proof;
    this.secondFactors = secondFactors;
    this.signIn = signIn;
    this.clients = clients;
    this.setupEnabled = setupEnabled;
  }

  // ---- sign-in -------------------------------------------------------------------------------------------------

  /** The code step: exactly one of {@code code} and {@code recoveryCode}; every refusal is the generic 401. */
  @PostMapping(path = ApiPaths.AUTH_LOGIN_SECOND_FACTOR, produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<?> signIn(HttpServletRequest request) {
    Map<String, String> body;
    try {
      body = BoundedJsonBody.read(request, MAX_BYTES,
        Map.of("challenge", CHALLENGE_MAX, "code", CODE_MAX, "recoveryCode", RECOVERY_CODE_MAX));
    } catch (BoundedJsonBody.Rejected rejected) {
      boolean tooLarge = rejected.rejection() == BoundedJsonBody.Rejection.TOO_LARGE;
      return ResponseEntity.status(tooLarge ? HttpStatus.PAYLOAD_TOO_LARGE : HttpStatus.BAD_REQUEST)
        .cacheControl(CacheControl.noStore())
        .body(Map.of("code", tooLarge ? "REQUEST_TOO_LARGE" : "LOGIN_INVALID_REQUEST"));
    }
    String code = body.get("code");
    String recoveryCode = body.get("recoveryCode");
    if (body.get("challenge") == null || (code == null) == (recoveryCode == null))
      return ResponseEntity.badRequest().cacheControl(CacheControl.noStore())
        .body(Map.of("code", "LOGIN_INVALID_REQUEST"));
    var completed = signIn.complete(body.get("challenge"), code, recoveryCode, clients.resolve(request));
    if (completed.recoveryCodeUsed())
      request.setAttribute(SecurityEventFilter.RECOVERY_CODE_USED, Boolean.TRUE);
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(completed.session());
  }

  // ---- account ---------------------------------------------------------------------------------------------------

  @GetMapping(path = ApiPaths.ACCOUNT_SECOND_FACTOR, produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<Map<String, Object>> status(HttpServletRequest request) {
    UserAccount owner = RequestOwner.require(request);
    var status = secondFactors.status(owner.getId());
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("enabled", status.enabled());
    body.put("enabledAt", status.enabledAt() == null ? null : status.enabledAt().toString());
    body.put("recoveryCodesLeft", status.recoveryCodesLeft());
    body.put("setupAvailable", setupEnabled);
    // ADR-0034: whether passkeys work here, how many the owner has, and whether Passkey required is on.
    body.put("passkeysAvailable", status.passkeysAvailable());
    body.put("passkeys", status.passkeys());
    body.put("passkeyRequired", status.passkeyRequired());
    return noStore(body);
  }

  @PostMapping(path = ApiPaths.ACCOUNT_SECOND_FACTOR_SETUP, produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<Map<String, Object>> setup(HttpServletRequest request) {
    requireSetupEnabled();
    var setup = withProof(request, Map.of("password", PASSWORD_MAX), true,
      (owner, body, check, keep) -> secondFactors.setup(owner, check));
    return noStore(SecretBody.of("otpauthUri", setup.otpauthUri(), "secret", setup.secret(), "expiresAt",
      setup.expiresAt().toString()));
  }

  @PostMapping(path = ApiPaths.ACCOUNT_SECOND_FACTOR_CONFIRM, produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<Map<String, Object>> confirm(HttpServletRequest request) {
    requireSetupEnabled();
    var issued = withProof(request, Map.of("code", CODE_MAX), false,
      (owner, body, check, keep) -> secondFactors.confirm(owner, required(body, "code"), keep, check));
    return noStore(SecretBody.of("recoveryCodes", issued.recoveryCodes()));
  }

  @PostMapping(path = ApiPaths.ACCOUNT_SECOND_FACTOR_RECOVERY_CODES, produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<Map<String, Object>> recoveryCodes(HttpServletRequest request) {
    var issued = withProof(request, Map.of("password", PASSWORD_MAX, "code", CODE_MAX, "passkey", PASSKEY_MAX), true,
      (owner, body, check, keep) -> secondFactors.regenerateRecoveryCodes(owner,
        new SecondFactorService.Proof(body.get("code"), null, body.get("passkey")), browserDigest(request), check));
    return noStore(SecretBody.of("recoveryCodes", issued.recoveryCodes()));
  }

  @PostMapping(path = ApiPaths.ACCOUNT_SECOND_FACTOR_DISABLE, produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<Map<String, Object>> disable(HttpServletRequest request) {
    withProof(request,
      Map.of("password", PASSWORD_MAX, "code", CODE_MAX, "recoveryCode", RECOVERY_CODE_MAX, "passkey", PASSKEY_MAX),
      true, (owner, body, check, keep) -> {
        secondFactors.disable(owner,
          new SecondFactorService.Proof(body.get("code"), body.get("recoveryCode"), body.get("passkey")),
          browserDigest(request), check);
        return null;
      });
    return noStore(Map.of("enabled", false));
  }

  // ---- proof -------------------------------------------------------------------------------------------------------

  @FunctionalInterface
  private interface Change<T> {
    /** {@code check} re-proves the session inside the changing transaction; {@code keep} is its stored digest. */
    T apply(java.util.UUID owner, Map<String, String> body, Runnable check, String keep);
  }

  /**
   * Reads the bounded body, proves the account password when {@code needsPassword} (the confirm step needs only the
   * session that started the setup), and runs the change with an in-transaction check of the same session.
   */
  private <T> T withProof(HttpServletRequest request, Map<String, Integer> fields, boolean needsPassword,
    Change<T> change) {
    AuthenticatedSession browser = RequestOwner.browserSession(request);
    String authorization = browser == null ? authorization(request) : null;
    UserAccount initial = browser == null ? bearerOwner(authorization) : null;
    Map<String, String> body = read(request, fields);
    String password = body.get("password");
    if (needsPassword && password == null)
      throw new SecondFactorFailure(SECOND_FACTOR_INVALID_REQUEST);
    if (browser != null) {
      String verified;
      if (needsPassword) {
        char[] secret = password.toCharArray();
        try {
          verified = proof.verify(browser, secret, hash -> hash);
        } catch (ResponseStatusException refused) {
          throw mapped(refused);
        } catch (RuntimeException unavailable) {
          throw new SecondFactorFailure(SECOND_FACTOR_FAILED);
        } finally {
          Arrays.fill(secret, '\0');
        }
      } else {
        try {
          verified = proof.readCurrentHash(browser);
        } catch (ResponseStatusException refused) {
          throw mapped(refused);
        } catch (RuntimeException unavailable) {
          throw new SecondFactorFailure(SECOND_FACTOR_FAILED);
        }
      }
      return change.apply(browser.ownerId(), body, () -> {
        if (!proof.current(browser, verified))
          throw new SecondFactorFailure(SECOND_FACTOR_SESSION_REQUIRED);
      }, browser.digest());
    }
    if (needsPassword) {
      char[] secret = password.toCharArray();
      // verifyAndClear zeroes the copy on every exit.
      if (!passwords.verifyAndClear(PasswordHashingService.Work.owner(initial.getId()), secret,
        initial.getPasswordHash()))
        throw new SecondFactorFailure(SECOND_FACTOR_REAUTH_FAILED);
    }
    String keep = AuthService.bearerDigest(authorization);
    return change.apply(initial.getId(), body, () -> requireCurrent(authorization, initial), keep);
  }

  /** The acting browser session's digest, to which a passkey challenge is bound; none for a bearer session. */
  private static String browserDigest(HttpServletRequest request) {
    AuthenticatedSession browser = RequestOwner.browserSession(request);
    return browser == null ? null : browser.digest();
  }

  private void requireSetupEnabled() {
    if (!setupEnabled)
      throw new SecondFactorFailure(SECOND_FACTOR_UNAVAILABLE);
  }

  private UserAccount bearerOwner(String authorization) {
    try {
      return auth.requireUser(authorization);
    } catch (ResponseStatusException refused) {
      throw new SecondFactorFailure(SECOND_FACTOR_SESSION_REQUIRED);
    }
  }

  private void requireCurrent(String authorization, UserAccount initial) {
    UserAccount current = bearerOwner(authorization);
    if (!current.getId().equals(initial.getId()))
      throw new SecondFactorFailure(SECOND_FACTOR_SESSION_REQUIRED);
    if (!current.getPasswordHash().equals(initial.getPasswordHash()))
      throw new SecondFactorFailure(SECOND_FACTOR_REAUTH_FAILED);
  }

  private static Map<String, String> read(HttpServletRequest request, Map<String, Integer> fields) {
    try {
      return BoundedJsonBody.read(request, MAX_BYTES, fields);
    } catch (BoundedJsonBody.Rejected rejected) {
      throw new SecondFactorFailure(rejected.rejection() == BoundedJsonBody.Rejection.TOO_LARGE
        ? SECOND_FACTOR_REQUEST_TOO_LARGE
        : SECOND_FACTOR_INVALID_REQUEST);
    }
  }

  private static String required(Map<String, String> body, String field) {
    String value = body.get(field);
    if (value == null)
      throw new SecondFactorFailure(SECOND_FACTOR_INVALID_REQUEST);
    return value;
  }

  private static String authorization(HttpServletRequest request) {
    var headers = Collections.list(request.getHeaders(HttpHeaders.AUTHORIZATION));
    if (headers.size() != 1)
      throw new SecondFactorFailure(SECOND_FACTOR_SESSION_REQUIRED);
    return headers.getFirst();
  }

  private static SecondFactorFailure mapped(ResponseStatusException refused) {
    return new SecondFactorFailure(switch (refused.getStatusCode().value()) {
      case 401 -> SECOND_FACTOR_SESSION_REQUIRED;
      case 403 -> SECOND_FACTOR_REAUTH_FAILED;
      case 400 -> SECOND_FACTOR_INVALID_REQUEST;
      default -> SECOND_FACTOR_FAILED;
    });
  }

  private static ResponseEntity<Map<String, Object>> noStore(Map<String, Object> body) {
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
  }

  @ExceptionHandler(SecondFactorFailure.class)
  ResponseEntity<Map<String, String>> failure(SecondFactorFailure failure) {
    return ResponseEntity.status(failure.code().status()).cacheControl(CacheControl.noStore())
      .body(Map.of("code", failure.code().name()));
  }

  @ExceptionHandler(ResponseStatusException.class)
  ResponseEntity<Map<String, String>> refused(ResponseStatusException failure) {
    int status = failure.getStatusCode().value();
    var builder = ResponseEntity.status(failure.getStatusCode()).cacheControl(CacheControl.noStore());
    String retry = failure.getHeaders().getFirst(HttpHeaders.RETRY_AFTER);
    if (status == 429 && retry != null && retry.matches("[1-9][0-9]{0,5}"))
      builder.header(HttpHeaders.RETRY_AFTER, retry);
    return builder.body(Map.of("code", switch (status) {
      case 401 -> "INVALID_CREDENTIALS";
      case 429 -> "RATE_LIMITED";
      case 503 -> "SECOND_FACTOR_FAILED";
      default -> "SECOND_FACTOR_REFUSED";
    }));
  }
}
