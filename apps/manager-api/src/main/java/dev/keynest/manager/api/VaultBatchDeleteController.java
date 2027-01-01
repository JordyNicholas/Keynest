package dev.keynest.manager.api;

import dev.keynest.manager.auth.AuthService;
import dev.keynest.manager.auth.AuthenticatedSession;
import dev.keynest.manager.auth.OwnerSessionProof;
import dev.keynest.manager.auth.RequestOwner;
import dev.keynest.manager.auth.UserAccount;
import dev.keynest.manager.http.ApiPaths;
import dev.keynest.manager.security.PasswordHashingService;
import dev.keynest.manager.vault.VaultBatchDeleteFailure;
import dev.keynest.manager.vault.VaultBatchDeleteService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Collections;
import java.util.Map;
import java.util.UUID;
import java.util.List;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import static dev.keynest.manager.vault.VaultBatchDeleteFailure.Code.*;

/**
 * Batch delete (#468): one request deletes up to {@link VaultBatchDeleteService#MAX_ITEMS} of the owner's items after a
 * fresh account password check. Bearer and CSRF-checked browser sessions both re-check, inside the deleting
 * transaction, that the same session and credential are still current.
 */
@RestController
public class VaultBatchDeleteController {
  private final AuthService auth;
  private final PasswordHashingService passwords;
  private final OwnerSessionProof proof;
  private final VaultBatchDeleteService batch;

  public VaultBatchDeleteController(AuthService auth, PasswordHashingService passwords, OwnerSessionProof proof,
    VaultBatchDeleteService batch) {
    this.auth = auth;
    this.passwords = passwords;
    this.proof = proof;
    this.batch = batch;
  }

  /** Moves the selected items to Recently deleted (ADR-0036 §3); the checks are unchanged. */
  @PostMapping(path = ApiPaths.VAULT_BATCH_DELETE, produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<VaultBatchDeleteService.Result> delete(HttpServletRequest request) {
    return run(request, batch::delete);
  }

  /** ADR-0036 §3: deletes items in Recently deleted permanently, with the same password and session checks. */
  @PostMapping(path = ApiPaths.VAULT_RECENTLY_DELETED_DELETE, produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<VaultBatchDeleteService.Result> deletePermanently(HttpServletRequest request) {
    return run(request, batch::deletePermanently);
  }

  private interface Action {
    VaultBatchDeleteService.Result apply(UUID owner, List<UUID> ids, Runnable authorizationCheck);
  }

  private ResponseEntity<VaultBatchDeleteService.Result> run(HttpServletRequest request, Action action) {
    var browser = RequestOwner.browserSession(request);
    VaultBatchDeleteService.Result result = browser != null
      ? deleteBrowser(request, browser, action)
      : deleteBearer(request, action);
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result);
  }

  private VaultBatchDeleteService.Result deleteBearer(HttpServletRequest request, Action action) {
    String authorization = authorization(request);
    UserAccount initial = auth.requireUser(authorization);
    try (var body = VaultBatchDeleteRequest.read(request)) {
      if (!passwords.verifyAndClear(PasswordHashingService.Work.owner(initial.getId()), body.accountPassword,
        initial.getPasswordHash()))
        throw new VaultBatchDeleteFailure(DELETE_REAUTH_FAILED);
      return action.apply(initial.getId(), body.itemIds, () -> requireCurrent(authorization, initial));
    }
  }

  private VaultBatchDeleteService.Result deleteBrowser(HttpServletRequest request, AuthenticatedSession browser,
    Action action) {
    try (var body = VaultBatchDeleteRequest.read(request)) {
      String verified;
      try {
        // Consumes the account password on every exit; reads the current credential of this exact session.
        verified = proof.verify(browser, body.accountPassword, hash -> hash);
      } catch (ResponseStatusException refused) {
        throw mapped(refused);
      } catch (RuntimeException unavailable) {
        throw new VaultBatchDeleteFailure(DELETE_FAILED);
      }
      // Inside the deleting transaction: a fresh persisted check of this session and the verified credential.
      return action.apply(browser.ownerId(), body.itemIds, () -> {
        if (!proof.current(browser, verified))
          throw new VaultBatchDeleteFailure(DELETE_SESSION_REQUIRED);
      });
    }
  }

  private static RuntimeException mapped(ResponseStatusException refused) {
    if (PasswordAttemptsLimited.is(refused))
      return refused;
    return new VaultBatchDeleteFailure(switch (refused.getStatusCode().value()) {
      case 401 -> DELETE_SESSION_REQUIRED;
      case 403 -> DELETE_REAUTH_FAILED;
      case 400 -> DELETE_INVALID_REQUEST;
      default -> DELETE_FAILED;
    });
  }

  private UserAccount requireCurrent(String authorization, UserAccount initial) {
    UserAccount current;
    try {
      current = auth.requireUser(authorization);
    } catch (ResponseStatusException ignored) {
      throw new VaultBatchDeleteFailure(DELETE_SESSION_REQUIRED);
    }
    if (!current.getId().equals(initial.getId()))
      throw new VaultBatchDeleteFailure(DELETE_SESSION_REQUIRED);
    if (!current.getPasswordHash().equals(initial.getPasswordHash()))
      throw new VaultBatchDeleteFailure(DELETE_REAUTH_FAILED);
    return current;
  }

  private static String authorization(HttpServletRequest request) {
    var headers = Collections.list(request.getHeaders(HttpHeaders.AUTHORIZATION));
    if (headers.size() != 1)
      throw new VaultBatchDeleteFailure(DELETE_SESSION_REQUIRED);
    return headers.getFirst();
  }

  @ExceptionHandler(ResponseStatusException.class)
  ResponseEntity<Map<String, String>> session(ResponseStatusException failure) {
    if (PasswordAttemptsLimited.is(failure))
      return PasswordAttemptsLimited.answer(failure);
    return ResponseEntity.status(failure.getStatusCode()).cacheControl(CacheControl.noStore())
      .body(Map.of("code", failure.getStatusCode().value() == 503 ? "DELETE_FAILED" : "DELETE_SESSION_REQUIRED"));
  }

  @ExceptionHandler(VaultBatchDeleteFailure.class)
  ResponseEntity<Map<String, String>> failure(VaultBatchDeleteFailure failure) {
    int status = switch (failure.code()) {
      case DELETE_SESSION_REQUIRED -> 401;
      case DELETE_REAUTH_FAILED -> 403;
      case DELETE_SELECTION_UNAVAILABLE -> 404;
      case DELETE_REQUEST_TOO_LARGE, DELETE_LIMIT_EXCEEDED -> 413;
      case DELETE_FAILED -> 503;
      default -> 400;
    };
    return ResponseEntity.status(status).cacheControl(CacheControl.noStore())
      .body(Map.of("code", failure.code().name()));
  }
}
