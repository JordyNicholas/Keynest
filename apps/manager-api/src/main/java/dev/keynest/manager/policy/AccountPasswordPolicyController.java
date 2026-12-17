package dev.keynest.manager.policy;

import dev.keynest.manager.auth.RequestOwner;
import dev.keynest.manager.http.ApiPaths;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping(ApiPaths.ACCOUNT_PASSWORD_POLICY)
public class AccountPasswordPolicyController {
  private final AccountPasswordPolicyService policies;

  public AccountPasswordPolicyController(AccountPasswordPolicyService policies) {
    this.policies = policies;
  }

  @GetMapping
  public ResponseEntity<AccountPasswordPolicyService.View> read(HttpServletRequest request) {
    // Bearer or, when enabled, CSRF-checked browser cookie (#413 slice 8).
    return ResponseEntity.ok().cacheControl(CacheControl.noStore())
      .body(policies.view(policies.effective(RequestOwner.require(request))));
  }

  @PutMapping
  public ResponseEntity<AccountPasswordPolicyService.View> update(HttpServletRequest request,
    @Valid @RequestBody AccountPasswordPolicyService.Settings settings) {
    return ResponseEntity.ok().cacheControl(CacheControl.noStore())
      .body(policies.update(RequestOwner.require(request), settings));
  }

  /** Converts between policy files, site rules strings and the account's rules; stores nothing (ADR-0030 §7). */
  @PostMapping("/convert") // ApiPaths.ACCOUNT_PASSWORD_POLICY_CONVERT
  public ResponseEntity<AccountPasswordPolicyService.Converted> convert(HttpServletRequest request,
    @Valid @RequestBody AccountPasswordPolicyService.ConvertRequest body) {
    return ResponseEntity.ok().cacheControl(CacheControl.noStore())
      .body(policies.convert(RequestOwner.require(request).getId(), body));
  }
}
