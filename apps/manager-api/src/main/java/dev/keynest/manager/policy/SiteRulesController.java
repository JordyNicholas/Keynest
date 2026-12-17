package dev.keynest.manager.policy;

import dev.keynest.manager.auth.RequestOwner;
import dev.keynest.manager.auth.UserAccount;
import dev.keynest.manager.http.ApiPaths;
import dev.keynest.manager.http.BoundedJsonBody;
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
  /** The URL field is capped at {@link SiteRulesCatalog#MAX_URL_LENGTH}; JSON escaping can add a little. */
  static final int MAX_BYTES = 8_192;
  private static final Map<String, Integer> FIELDS = Map.of("url", SiteRulesCatalog.MAX_URL_LENGTH);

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
  public ResponseEntity<Lookup> lookup(HttpServletRequest request) {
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
    ItemPasswordPolicies.ItemRules rules = itemPolicies.resolve(account, url);
    SiteRulesCatalog.Site site = rules.site();
    Lookup lookup = new Lookup(SiteRulesCatalog.httpsHost(url),
      site == null ? null : new Site(site.domain(), site.text(), catalog.dataset()), rules.status(),
      new Policy(rules.policy().id(), AccountPasswordPolicyService.Rules.from(rules.policy())),
      new Policy(account.policy().id(), AccountPasswordPolicyService.Rules.from(account.policy())), rules.notKept(),
      rules.changePasswordUrl());
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(lookup);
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
