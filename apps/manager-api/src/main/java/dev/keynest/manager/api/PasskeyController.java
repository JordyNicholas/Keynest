package dev.keynest.manager.api;

import dev.keynest.manager.auth.AuthenticatedSession;
import dev.keynest.manager.auth.OwnerSessionProof;
import dev.keynest.manager.auth.RequestOwner;
import dev.keynest.manager.auth.secondfactor.PasskeyService;
import dev.keynest.manager.auth.secondfactor.SecondFactorFailure;
import dev.keynest.manager.auth.secondfactor.SecondFactorService;
import dev.keynest.manager.http.ApiPaths;
import dev.keynest.manager.http.BoundedJsonBody;
import dev.keynest.manager.security.SecurityEventLogger;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiFunction;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import static dev.keynest.manager.auth.secondfactor.SecondFactorFailure.Code.*;

/**
 * Passkeys as a second factor (ADR-0034 §5). Browser sessions only: a bearer session is refused, and with passkeys off
 * on this installation every route answers 404. Routes that change the passkeys or the switch re-check the account
 * password where they need it and, inside the changing transaction, that the same session and password are current.
 * Every answer is no-store; no answer ever holds a key or a credential ID.
 */
@RestController
public class PasskeyController {
  private static final int PASSWORD_MAX = 32768;
  private static final int CODE_MAX = 16;
  private static final int RECOVERY_CODE_MAX = 64;
  private static final int NAME_MAX = 256;

  private final PasskeyService passkeys;
  private final OwnerSessionProof proof;

  public PasskeyController(PasskeyService passkeys, OwnerSessionProof proof) {
    this.passkeys = passkeys;
    this.proof = proof;
  }

  @GetMapping(path = ApiPaths.ACCOUNT_PASSKEYS, produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<Map<String, Object>> list(HttpServletRequest request) {
    AuthenticatedSession browser = browser(request);
    var listing = passkeys.list(browser.ownerId());
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("required", listing.required());
    body.put("passkeys", listing.passkeys().stream().map(PasskeyController::summary).toList());
    return noStore(body);
  }

  /** Creation options: the password and a current code, or a passkey (only a passkey with Passkey required on). */
  @PostMapping(path = ApiPaths.ACCOUNT_PASSKEYS_OPTIONS, produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<Map<String, Object>> options(HttpServletRequest request) {
    var options = withPassword(request,
      Map.of("password", PASSWORD_MAX, "code", CODE_MAX, "passkey", SecondFactorController.PASSKEY_MAX), Set.of(),
      (browser, body) -> check -> passkeys.creationOptions(browser.ownerId(), browser.digest(),
        new SecondFactorService.Proof(body.get("code"), null, body.get("passkey")), check));
    return noStore(Map.of("options", options));
  }

  /** Stores the passkey the browser made for this session's creation options. */
  @PostMapping(path = ApiPaths.ACCOUNT_PASSKEYS, produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<Map<String, Object>> add(HttpServletRequest request) {
    var added = withoutPassword(request, Map.of("name", NAME_MAX, "credential", SecondFactorController.PASSKEY_MAX),
      (browser, body) -> check -> passkeys.add(browser.ownerId(), browser.digest(), body.get("name"),
        body.get("credential"), check));
    return noStore(summary(added));
  }

  @PostMapping(path = ApiPaths.ACCOUNT_PASSKEY_RENAME, produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<Map<String, Object>> rename(HttpServletRequest request, @PathVariable("id") String id) {
    UUID passkey = id(id);
    var renamed = withoutPassword(request, Map.of("name", NAME_MAX),
      (browser, body) -> check -> passkeys.rename(browser.ownerId(), passkey, body.get("name"), check));
    return noStore(summary(renamed));
  }

  /** Removes one passkey with the password; the last one stays while Passkey required is on. */
  @PostMapping(path = ApiPaths.ACCOUNT_PASSKEY_REMOVE, produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<Map<String, Object>> remove(HttpServletRequest request, @PathVariable("id") String id) {
    UUID passkey = id(id);
    withPassword(request, Map.of("password", PASSWORD_MAX), Set.of(), (browser, body) -> check -> {
      passkeys.remove(browser.ownerId(), passkey, check);
      return null;
    });
    return noStore(Map.of("removed", true));
  }

  /**
   * Passkey required on (the password and a passkey; other sessions are signed out) or off (the password and a passkey
   * or a recovery code).
   */
  @PostMapping(path = ApiPaths.ACCOUNT_PASSKEYS_REQUIRED, produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<Map<String, Object>> required(HttpServletRequest request) {
    boolean[] on = new boolean[1];
    withPassword(request, Map.of("password", PASSWORD_MAX, "passkey", SecondFactorController.PASSKEY_MAX,
      "recoveryCode", RECOVERY_CODE_MAX, "code", CODE_MAX), Set.of("required"), (browser, body) -> {
        String required = body.get("required");
        if (required == null)
          throw new SecondFactorFailure(SECOND_FACTOR_INVALID_REQUEST);
        on[0] = Boolean.parseBoolean(required);
        request.setAttribute(SecurityEventFilter.ACTION,
          on[0] ? SecurityEventLogger.Action.PASSKEY_REQUIRED_ON : SecurityEventLogger.Action.PASSKEY_REQUIRED_OFF);
        return check -> {
          passkeys.setRequired(browser.ownerId(), browser.digest(), on[0],
            new SecondFactorService.Proof(body.get("code"), body.get("recoveryCode"), body.get("passkey")), check);
          return null;
        };
      });
    return noStore(Map.of("required", on[0]));
  }

  // ---- proof -------------------------------------------------------------------------------------------------------

  /** {@code change} builds the work once the body is read; the work receives the in-transaction session check. */
  private <T> T withPassword(HttpServletRequest request, Map<String, Integer> fields, Set<String> booleans,
    BiFunction<AuthenticatedSession, Map<String, String>, java.util.function.Function<Runnable, T>> change) {
    AuthenticatedSession browser = browser(request);
    Map<String, String> body = read(request, fields, booleans);
    String password = body.get("password");
    if (password == null)
      throw new SecondFactorFailure(SECOND_FACTOR_INVALID_REQUEST);
    var work = change.apply(browser, body);
    char[] secret = password.toCharArray();
    String verified;
    try {
      verified = proof.verify(browser, secret, hash -> hash);
    } catch (ResponseStatusException refused) {
      throw mapped(refused);
    } catch (RuntimeException unavailable) {
      throw new SecondFactorFailure(SECOND_FACTOR_FAILED);
    } finally {
      Arrays.fill(secret, '\0');
    }
    return work.apply(current(browser, verified));
  }

  private <T> T withoutPassword(HttpServletRequest request, Map<String, Integer> fields,
    BiFunction<AuthenticatedSession, Map<String, String>, java.util.function.Function<Runnable, T>> change) {
    AuthenticatedSession browser = browser(request);
    Map<String, String> body = read(request, fields, Set.of());
    var work = change.apply(browser, body);
    String verified;
    try {
      verified = proof.readCurrentHash(browser);
    } catch (ResponseStatusException refused) {
      throw mapped(refused);
    } catch (RuntimeException unavailable) {
      throw new SecondFactorFailure(SECOND_FACTOR_FAILED);
    }
    return work.apply(current(browser, verified));
  }

  private Runnable current(AuthenticatedSession browser, String verified) {
    return () -> {
      if (!proof.current(browser, verified))
        throw new SecondFactorFailure(SECOND_FACTOR_SESSION_REQUIRED);
    };
  }

  /** Passkeys off: 404 before anything else. A bearer session: refused. */
  private AuthenticatedSession browser(HttpServletRequest request) {
    if (!passkeys.available())
      throw new SecondFactorFailure(PASSKEY_UNAVAILABLE);
    RequestOwner.require(request);
    AuthenticatedSession browser = RequestOwner.browserSession(request);
    if (browser == null)
      throw new SecondFactorFailure(PASSKEY_BROWSER_SESSION_REQUIRED);
    return browser;
  }

  private static UUID id(String id) {
    try {
      UUID parsed = UUID.fromString(id);
      if (!parsed.toString().equals(id.toLowerCase(java.util.Locale.ROOT)))
        throw new IllegalArgumentException();
      return parsed;
    } catch (IllegalArgumentException invalid) {
      throw new SecondFactorFailure(PASSKEY_NOT_FOUND);
    }
  }

  private static Map<String, String> read(HttpServletRequest request, Map<String, Integer> fields,
    Set<String> booleans) {
    try {
      return BoundedJsonBody.read(request, SecondFactorController.MAX_BYTES, fields, booleans);
    } catch (BoundedJsonBody.Rejected rejected) {
      throw new SecondFactorFailure(rejected.rejection() == BoundedJsonBody.Rejection.TOO_LARGE
        ? SECOND_FACTOR_REQUEST_TOO_LARGE
        : SECOND_FACTOR_INVALID_REQUEST);
    }
  }

  private static RuntimeException mapped(ResponseStatusException refused) {
    if (PasswordAttemptsLimited.is(refused))
      return refused;
    return new SecondFactorFailure(switch (refused.getStatusCode().value()) {
      case 401 -> SECOND_FACTOR_SESSION_REQUIRED;
      case 403 -> SECOND_FACTOR_REAUTH_FAILED;
      case 400 -> SECOND_FACTOR_INVALID_REQUEST;
      default -> SECOND_FACTOR_FAILED;
    });
  }

  private static Map<String, Object> summary(PasskeyService.Summary passkey) {
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("id", passkey.id().toString());
    body.put("name", passkey.name());
    body.put("createdAt", passkey.createdAt().toString());
    body.put("lastUsedAt", passkey.lastUsedAt() == null ? null : passkey.lastUsedAt().toString());
    body.put("backedUp", passkey.backedUp());
    return body;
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
    if (PasswordAttemptsLimited.is(failure))
      return PasswordAttemptsLimited.answer(failure);
    return ResponseEntity.status(failure.getStatusCode()).cacheControl(CacheControl.noStore()).body(
      Map.of("code", failure.getStatusCode().value() == 401 ? "SECOND_FACTOR_SESSION_REQUIRED" : "PASSKEY_REFUSED"));
  }
}
