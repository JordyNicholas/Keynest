package dev.keynest.manager.policy;

import dev.keynest.manager.auth.RequestOwner;
import dev.keynest.manager.auth.UserAccount;
import dev.keynest.manager.http.ApiPaths;
import dev.keynest.policy.rules.PasswordRulesException;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * ADR-0046 §3: corrects an item's own rules from what a website said when it refused a password. No AI and no Vault
 * item is involved: the rules come in the body, as in the site rules lookup, and nothing is stored or logged.
 */
@RestController
public class ItemRulesCorrectionController {
  private final ItemRulesCorrectionService corrections;

  public ItemRulesCorrectionController(ItemRulesCorrectionService corrections) {
    this.corrections = corrections;
  }

  @PostMapping(ApiPaths.VAULT_ITEM_RULES_CORRECT)
  public ResponseEntity<?> correct(HttpServletRequest request) {
    UserAccount owner = RequestOwner.require(request);
    ItemRulesCorrectionRequest asked = ItemRulesCorrectionRequest.read(request);
    try {
      return ResponseEntity.ok().cacheControl(CacheControl.noStore())
        .body(corrections.correct(owner.getId(), ItemRulesText.normalize(asked.itemRules()), asked.stated()));
    } catch (PasswordRulesException malformed) {
      return refused(malformed.code());
    } catch (IllegalArgumentException refused) {
      return refused(refused.getMessage());
    }
  }

  /** The same error shape as a Vault save that refuses the item's own rules (ADR-0032 §4). */
  private static ResponseEntity<Map<String, Object>> refused(String code) {
    return ResponseEntity.badRequest().cacheControl(CacheControl.noStore())
      .body(Map.of("code", "VAULT_ITEM_RULES", "violations", List.of(code)));
  }
}
