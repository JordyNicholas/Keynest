package dev.keynest.manager.policy;

import dev.keynest.manager.auth.RequestOwner;
import dev.keynest.manager.auth.UserAccount;
import dev.keynest.manager.http.ApiPaths;
import dev.keynest.manager.http.BoundedJsonBody;
import dev.keynest.policy.rules.PasswordRulesException;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * The rules a Vault item with a given URL is generated and saved under, and its change-password link (ADR-0030 §3,
 * §4, §7). The item URL goes in a small JSON body rather than the query string, so it stays out of access logs and
 * browser history. It reads the pinned site list and the owner's own settings, stores nothing and is never cached.
 */
@RestController
public class SiteRulesController {
  /**
   * The URL field is capped at {@link SiteRulesCatalog#MAX_URL_LENGTH} and the item's own rules at twice the parser's
   * limit before trimming; JSON escaping can add a little.
   */
  static final int MAX_BYTES = 16_384;
  private static final Map<String, Integer> FIELDS = Map.of("url", SiteRulesCatalog.MAX_URL_LENGTH, "itemRules",
    2 * ItemRulesText.MAX_LENGTH);

  private final AccountPasswordPolicyService accountPolicies;
  private final ItemPasswordPolicies itemPolicies;
  private final SiteRulesCatalog catalog;

  public SiteRulesController(AccountPasswordPolicyService accountPolicies, ItemPasswordPolicies itemPolicies,
    SiteRulesCatalog catalog) {
    this.accountPolicies = accountPolicies;
    this.itemPolicies = itemPolicies;
    this.catalog = catalog;
  }

  @PostMapping(ApiPaths.VAULT_SITE_RULES)
  public ResponseEntity<?> lookup(HttpServletRequest request) {
    UserAccount owner = RequestOwner.require(request);
    Map<String, String> body;
    try {
      body = BoundedJsonBody.read(request, MAX_BYTES, FIELDS);
    } catch (BoundedJsonBody.Rejected rejected) {
      throw new ResponseStatusException(rejected.rejection() == BoundedJsonBody.Rejection.TOO_LARGE
        ? HttpStatus.PAYLOAD_TOO_LARGE
        : HttpStatus.BAD_REQUEST, "invalid site rules request");
    }
    String url = body.get("url");
    AccountPasswordPolicyService.AccountRules account = accountPolicies.forItemsRead(owner.getId());
    ItemPasswordPolicies.ItemRules rules;
    try {
      // ADR-0032 §7: with the item's own rules, the answer says whether they would apply; nothing is stored.
      rules = itemPolicies.resolve(account, url, ItemRulesText.normalize(body.get("itemRules")));
    } catch (PasswordRulesException malformed) {
      return refused(malformed.code());
    } catch (IllegalArgumentException refused) {
      return refused(refused.getMessage());
    }
    SiteRulesCatalog.Site site = rules.site();
    Lookup lookup = new Lookup(SiteRulesCatalog.httpsHost(url),
      site == null ? null : new Site(site.domain(), site.text(), catalog.dataset()), rules.status(),
      new Policy(rules.policy().id(), AccountPasswordPolicyService.Rules.from(rules.policy())),
      new Policy(account.policy().id(), AccountPasswordPolicyService.Rules.from(account.policy())), rules.notKept(),
      rules.changePasswordUrl());
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(lookup);
  }

  /** The same error shape as a Vault save that refuses the item's own rules (ADR-0032 §4). */
  private static ResponseEntity<Map<String, Object>> refused(String code) {
    return ResponseEntity.badRequest().cacheControl(CacheControl.noStore())
      .body(Map.of("code", "VAULT_ITEM_RULES", "violations", List.of(code)));
  }

  /**
   * The answer. {@code host} is the URL's {@code https} host, or {@code null}; {@code site} is the listed site whether
   * or not its rules apply; {@code policy} is what the item is generated and saved under, and {@code accountPolicy}
   * the account's own rules beside it; {@code notKept} names the account rules that gave way to the site.
   */
  public record Lookup(String host, Site site, ItemPasswordPolicies.Status status, Policy policy, Policy accountPolicy,
    List<String> notKept, String changePasswordUrl) {
    public Lookup {
      notKept = List.copyOf(notKept);
    }
  }

  /** A listed site: its domain in the list, its rules as published, and the date of the copy. */
  public record Site(String domain, String rules, String dataset) {
  }

  public record Policy(String id, AccountPasswordPolicyService.Rules rules) {
  }
}
