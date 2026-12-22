package dev.keynest.manager.vault;

import dev.keynest.manager.auth.RequestOwner;
import dev.keynest.manager.auth.RevealBudget;
import dev.keynest.manager.auth.UserAccount;
import dev.keynest.manager.http.ApiPaths;
import dev.keynest.manager.policy.AccountPasswordPolicyService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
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
 * ADR-0039 §1: how many items a draft of the account rules would affect, in counts only. It takes the same body as
 * saving the rules and saves nothing. Each preview counts as one reveal for a browser session's reveal budget
 * (ADR-0033 §2), because counts against chosen drafts can tell lengths and pieces of passwords. It shares the health
 * report's admission: one check at a time per owner and two per instance.
 */
@RestController
public class PolicyImpactController {
  private final VaultHealthService health;
  private final VaultHealthAdmission admission;
  private final AccountPasswordPolicyService policies;
  private final RevealBudget revealBudget;

  public PolicyImpactController(VaultHealthService health, VaultHealthAdmission admission,
    AccountPasswordPolicyService policies, RevealBudget revealBudget) {
    this.health = health;
    this.admission = admission;
    this.policies = policies;
    this.revealBudget = revealBudget;
  }

  @PostMapping(path = ApiPaths.ACCOUNT_PASSWORD_POLICY_PREVIEW, produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<VaultHealthService.Impact> preview(HttpServletRequest request,
    @Valid @RequestBody AccountPasswordPolicyService.Settings settings) {
    UserAccount owner = RequestOwner.require(request);
    AccountPasswordPolicyService.AccountRules draft = policies.draft(owner.getId(), settings);
    try (var lease = admission.acquire(owner.getId())) {
      if (!revealBudget.admit(RequestOwner.browserSession(request)))
        throw new UnlockRequired();
      return ResponseEntity.ok().cacheControl(CacheControl.noStore()).header(HttpHeaders.PRAGMA, "no-cache")
        .header(HttpHeaders.EXPIRES, "0").body(health.impact(owner, draft));
    }
  }

  static final class UnlockRequired extends RuntimeException {
    private static final long serialVersionUID = 1L;
    UnlockRequired() {
      super("reveal unlock required", null, false, false);
    }
  }

  /** The same answer as a reveal over the budget; Manager Web asks for the password and tries again. */
  @ExceptionHandler(UnlockRequired.class)
  ResponseEntity<Map<String, String>> unlockRequired() {
    return ResponseEntity.status(HttpStatus.FORBIDDEN).cacheControl(CacheControl.noStore())
      .body(Map.of("error", "reveal_unlock_required"));
  }

  @ExceptionHandler(RevealBudget.Unavailable.class)
  ResponseEntity<Map<String, String>> budgetUnavailable() {
    return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).cacheControl(CacheControl.noStore())
      .body(Map.of("error", "reveal_unavailable"));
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
