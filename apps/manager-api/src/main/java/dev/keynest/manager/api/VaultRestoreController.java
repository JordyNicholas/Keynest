package dev.keynest.manager.api;

import dev.keynest.manager.http.ApiPaths;
import dev.keynest.manager.auth.AuthService;
import dev.keynest.manager.auth.AuthenticatedSession;
import dev.keynest.manager.auth.OwnerSessionProof;
import dev.keynest.manager.auth.RequestOwner;
import dev.keynest.manager.auth.UserAccount;
import dev.keynest.manager.security.PasswordHashingService;
import dev.keynest.manager.vault.VaultRestoreFailure;
import dev.keynest.manager.vault.VaultRestorePlans;
import dev.keynest.manager.vault.VaultRestoreService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Collections;
import java.util.Map;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import static dev.keynest.manager.vault.VaultRestoreFailure.Code.*;

@RestController
public class VaultRestoreController {
  private final AuthService auth;
  private final PasswordHashingService passwords;
  private final VaultRestoreService restore;
  private final VaultRestorePlans plans;
  private final OwnerSessionProof proof;
  public VaultRestoreController(AuthService auth, PasswordHashingService passwords, VaultRestoreService restore,
    VaultRestorePlans plans, OwnerSessionProof proof) {
    this.proof = proof;
    this.auth = auth;
    this.passwords = passwords;
    this.restore = restore;
    this.plans = plans;
  }
  @PostMapping(ApiPaths.VAULT_RESTORE_PREVIEW)
  public VaultRestorePlans.Ticket preview(HttpServletRequest request) {
    // #413 slice 7: a CSRF-checked browser session binds the plan to that exact session and credential version.
    var browser = RequestOwner.browserSession(request);
    if (browser != null)
      try (var body = VaultRestoreRequest.read(request, false)) {
        var preview = restore.preview(browser.ownerId(), body.file, body.passphrase, body.decisions);
        return plans.issue(VaultRestorePlans.browserBinding(browser, currentHash(browser)), preview);
      }
    String authorization = authorization(request);
    UserAccount initial = auth.requireUser(authorization);
    try (var body = VaultRestoreRequest.read(request, false)) {
      var preview = restore.preview(initial.getId(), body.file, body.passphrase, body.decisions);
      return plans.issue(VaultRestorePlans.binding(authorization, requireCurrent(authorization, initial)), preview);
    }
  }
  @PostMapping(ApiPaths.VAULT_RESTORE_APPLY)
  public VaultRestoreService.Result apply(HttpServletRequest request) {
    var browser = RequestOwner.browserSession(request);
    if (browser != null)
      return applyBrowser(request, browser);
    String authorization = authorization(request);
    UserAccount initial = auth.requireUser(authorization);
    try (var body = VaultRestoreRequest.read(request, true)) {
      if (!passwords.verifyAndClear(PasswordHashingService.Work.owner(initial.getId()), body.accountPassword,
        initial.getPasswordHash()))
        throw new VaultRestoreFailure(RESTORE_REAUTH_FAILED);
      UserAccount current = requireCurrent(authorization, initial);
      var plan = plans.consume(body.planId, VaultRestorePlans.binding(authorization, current));
      if (!body.confirmUpdates && plan.decisions().stream()
        .anyMatch(decision -> decision.action() == dev.keynest.manager.vault.VaultRestoreDecision.Action.UPDATE))
        throw new VaultRestoreFailure(RESTORE_SELECTION_INVALID);
      return restore.restore(current.getId(), body.file, body.passphrase, plan.snapshot(), plan.decisions(),
        () -> requireCurrent(authorization, initial));
    }
  }
  private VaultRestoreService.Result applyBrowser(HttpServletRequest request, AuthenticatedSession browser) {
    try (var body = VaultRestoreRequest.read(request, true)) {
      String verified;
      try {
        // Consumes the account password on every exit; reads the current credential of this exact session.
        verified = proof.verify(browser, body.accountPassword, hash -> hash);
      } catch (ResponseStatusException refused) {
        throw mapped(refused);
      } catch (RuntimeException unavailable) {
        // Store, SQL or timeout failures stay a fixed 503 without detail.
        throw new VaultRestoreFailure(RESTORE_FAILED);
      }
      var plan = plans.consume(body.planId, VaultRestorePlans.browserBinding(browser, verified));
      if (!body.confirmUpdates && plan.decisions().stream()
        .anyMatch(decision -> decision.action() == dev.keynest.manager.vault.VaultRestoreDecision.Action.UPDATE))
        throw new VaultRestoreFailure(RESTORE_SELECTION_INVALID);
      // Inside the receiving transaction: a fresh persisted check of this session and the verified credential.
      return restore.restore(browser.ownerId(), body.file, body.passphrase, plan.snapshot(), plan.decisions(), () -> {
        if (!proof.current(browser, verified))
          throw new VaultRestoreFailure(RESTORE_SESSION_REQUIRED);
      });
    }
  }

  /** Fresh read of this exact browser session's current credential; revoked or expired sessions fail closed. */
  private String currentHash(AuthenticatedSession browser) {
    try {
      return proof.readCurrentHash(browser);
    } catch (ResponseStatusException refused) {
      throw mapped(refused);
    } catch (RuntimeException unavailable) {
      throw new VaultRestoreFailure(RESTORE_FAILED);
    }
  }

  private static RuntimeException mapped(ResponseStatusException refused) {
    if (PasswordAttemptsLimited.is(refused))
      return refused;
    return new VaultRestoreFailure(switch (refused.getStatusCode().value()) {
      case 401 -> RESTORE_SESSION_REQUIRED;
      case 403 -> RESTORE_REAUTH_FAILED;
      case 400 -> RESTORE_INVALID_REQUEST;
      default -> RESTORE_FAILED;
    });
  }

  private UserAccount requireCurrent(String authorization, UserAccount initial) {
    UserAccount current;
    try {
      current = auth.requireUser(authorization);
    } catch (ResponseStatusException ignored) {
      throw new VaultRestoreFailure(RESTORE_SESSION_REQUIRED);
    }
    if (!current.getId().equals(initial.getId()))
      throw new VaultRestoreFailure(RESTORE_SESSION_REQUIRED);
    if (!current.getPasswordHash().equals(initial.getPasswordHash()))
      throw new VaultRestoreFailure(RESTORE_REAUTH_FAILED);
    return current;
  }
  private static String authorization(HttpServletRequest request) {
    var headers = Collections.list(request.getHeaders(HttpHeaders.AUTHORIZATION));
    if (headers.size() != 1)
      throw new VaultRestoreFailure(RESTORE_SESSION_REQUIRED);
    return headers.getFirst();
  }
  @ExceptionHandler(ResponseStatusException.class)
  ResponseEntity<Map<String, String>> session(ResponseStatusException failure) {
    if (PasswordAttemptsLimited.is(failure))
      return PasswordAttemptsLimited.answer(failure);
    return ResponseEntity.status(failure.getStatusCode()).cacheControl(CacheControl.noStore())
      .body(Map.of("code", failure.getStatusCode().value() == 503 ? "RESTORE_BUSY" : "RESTORE_SESSION_REQUIRED"));
  }
  @ExceptionHandler(VaultRestoreFailure.class)
  ResponseEntity<Map<String, String>> failure(VaultRestoreFailure failure) {
    int status = switch (failure.code()) {
      case RESTORE_SESSION_REQUIRED -> 401;
      case RESTORE_REAUTH_FAILED -> 403;
      case RESTORE_OWNER_UNAVAILABLE -> 404;
      case RESTORE_CHANGED, RESTORE_PLAN_INVALID -> 409;
      case RESTORE_LIMIT_EXCEEDED, RESTORE_REQUEST_TOO_LARGE, RESTORE_COMPARISON_LIMIT -> 413;
      case RESTORE_EMPTY -> 422;
      case RESTORE_BUSY, RESTORE_FAILED -> 503;
      default -> 400;
    };
    return ResponseEntity.status(status).cacheControl(CacheControl.noStore())
      .body(Map.of("code", failure.code().name()));
  }
}
