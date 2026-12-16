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
import org.springframework.web.bind.annotation.RestController;

/**
 * The Vault health report (ADR-0028). Owner-scoped from the session (bearer or CSRF-checked browser session); no
 * request body and no account password (D24 question 4). The answer is never cached.
 */
@RestController
public class VaultHealthController {

  /** Seconds a refused caller waits before trying again; a check of a large Vault takes a few seconds. */
  static final String RETRY_AFTER_SECONDS = "5";
  private final VaultHealthService health;
  private final VaultHealthAdmission admission;

  public VaultHealthController(VaultHealthService health, VaultHealthAdmission admission) {
    this.health = health;
    this.admission = admission;
  }

  @PostMapping(path = ApiPaths.VAULT_HEALTH, produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<VaultHealthService.Report> check(HttpServletRequest request) {
    UserAccount owner = RequestOwner.require(request);
    try (var lease = admission.acquire(owner.getId())) {
      return ResponseEntity.ok().cacheControl(CacheControl.noStore()).header(HttpHeaders.PRAGMA, "no-cache")
        .header(HttpHeaders.EXPIRES, "0").body(health.check(owner));
    }
  }

  @ExceptionHandler(VaultHealthAdmission.Busy.class)
  ResponseEntity<Map<String, String>> busy() {
    return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).cacheControl(CacheControl.noStore())
      .header(HttpHeaders.RETRY_AFTER, RETRY_AFTER_SECONDS).body(Map.of("code", "VAULT_HEALTH_BUSY"));
  }

  /** ADR-0025: the rollback anchor could not check the read, so no report is given. */
  @ExceptionHandler(VaultAnchorUnavailable.class)
  ResponseEntity<Map<String, String>> anchorUnavailable() {
    return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).cacheControl(CacheControl.noStore())
      .body(Map.of("code", "VAULT_ANCHOR_UNAVAILABLE"));
  }
}
