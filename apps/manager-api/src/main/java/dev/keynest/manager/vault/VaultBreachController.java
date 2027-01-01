package dev.keynest.manager.vault;

import dev.keynest.manager.auth.RequestOwner;
import dev.keynest.manager.auth.UserAccount;
import dev.keynest.manager.http.ApiPaths;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * ADR-0045 §5: which saved items a breach affects. Owner-scoped from the session, no account password and no secret in
 * the answer, as the health report (ADR-0028), whose one-at-a-time limit it shares.
 */
@RestController
public class VaultBreachController {
  private final VaultBreachService breaches;
  private final VaultHealthAdmission admission;

  public VaultBreachController(VaultBreachService breaches, VaultHealthAdmission admission) {
    this.breaches = breaches;
    this.admission = admission;
  }

  @PostMapping(path = ApiPaths.VAULT_BREACH_CHECK, produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<VaultBreachService.Report> check(HttpServletRequest request,
    @RequestBody VaultBreachService.Search search) {
    UserAccount owner = RequestOwner.require(request);
    try (var lease = admission.acquire(owner.getId())) {
      return ResponseEntity.ok().cacheControl(CacheControl.noStore()).header(HttpHeaders.PRAGMA, "no-cache")
        .header(HttpHeaders.EXPIRES, "0").body(breaches.check(owner, search));
    }
  }

  @ExceptionHandler(VaultBreachService.Invalid.class)
  ResponseEntity<Map<String, String>> invalid() {
    return ResponseEntity.badRequest().cacheControl(CacheControl.noStore())
      .body(Map.of("code", "VAULT_BREACH_CHECK_INVALID"));
  }

  @ExceptionHandler(VaultHealthAdmission.Busy.class)
  ResponseEntity<Map<String, String>> busy() {
    return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).cacheControl(CacheControl.noStore())
      .header(HttpHeaders.RETRY_AFTER, VaultHealthController.RETRY_AFTER_SECONDS)
      .body(Map.of("code", "VAULT_HEALTH_BUSY"));
  }

  @ExceptionHandler(VaultAnchorUnavailable.class)
  ResponseEntity<Map<String, String>> anchorUnavailable() {
    return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).cacheControl(CacheControl.noStore())
      .body(Map.of("code", "VAULT_ANCHOR_UNAVAILABLE"));
  }
}
