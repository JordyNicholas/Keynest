package dev.keynest.manager.policy;

import dev.keynest.manager.config.AiProperties;
import dev.keynest.manager.auth.RequestOwner;
import dev.keynest.manager.http.ApiPaths;
import dev.keynest.manager.http.BoundedJsonBody;
import dev.keynest.policy.rules.PasswordRulesParser;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping(ApiPaths.ACCOUNT_PASSWORD_POLICY)
public class AccountPasswordPolicyController {
  private final AccountPasswordPolicyService policies;
  private final AiProperties ai;

  public AccountPasswordPolicyController(AccountPasswordPolicyService policies, AiProperties ai) {
    this.policies = policies;
    this.ai = ai;
  }

  @GetMapping
  public ResponseEntity<AccountPasswordPolicyService.View> read(HttpServletRequest request) {
    // Bearer or, when enabled, CSRF-checked browser cookie (#413 slice 8).
    return ResponseEntity.ok().cacheControl(CacheControl.noStore())
      .body(policies.current(RequestOwner.require(request)).withAiRulesSuggest(ai.rulesSuggestOffered()));
  }

  @PutMapping
  public ResponseEntity<AccountPasswordPolicyService.View> update(HttpServletRequest request,
    @Valid @RequestBody AccountPasswordPolicyService.Settings settings) {
    return ResponseEntity.ok().cacheControl(CacheControl.noStore())
      .body(policies.update(RequestOwner.require(request), settings).withAiRulesSuggest(ai.rulesSuggestOffered()));
  }

  /** JSON-escaped policy files grow a little; the field caps below are the real limits. */
  static final int CONVERT_MAX_BYTES = 65_536;
  private static final Map<String, Integer> CONVERT_FIELDS = Map.of("policyFile",
    AccountPasswordPolicyService.MAX_POLICY_FILE_LENGTH, "siteRules", PasswordRulesParser.MAX_INPUT_LENGTH);

  /**
   * Converts between policy files, site rules strings and the account's rules; stores nothing (ADR-0030 §7). The body
   * is read with a byte cap before parsing, and a refusal never names what the body held.
   */
  @PostMapping("/convert") // ApiPaths.ACCOUNT_PASSWORD_POLICY_CONVERT
  public ResponseEntity<AccountPasswordPolicyService.Converted> convert(HttpServletRequest request) {
    var owner = RequestOwner.require(request);
    Map<String, String> body;
    try {
      body = BoundedJsonBody.read(request, CONVERT_MAX_BYTES, CONVERT_FIELDS);
    } catch (BoundedJsonBody.Rejected rejected) {
      throw new ResponseStatusException(rejected.rejection() == BoundedJsonBody.Rejection.TOO_LARGE
        ? HttpStatus.PAYLOAD_TOO_LARGE
        : HttpStatus.BAD_REQUEST, "invalid conversion request");
    }
    var converted = policies.convert(owner.getId(),
      new AccountPasswordPolicyService.ConvertRequest(body.get("policyFile"), body.get("siteRules")));
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(converted);
  }
}
